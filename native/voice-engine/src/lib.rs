//! Bounded 16 kHz mono voice path. The platform must supply authorized PCM.
//! The echo reference is optional and must already be time-aligned; this is
//! not a substitute for a device-calibrated acoustic echo canceller.
use opus_rs::{Application, OpusDecoder, OpusEncoder};


pub const SAMPLE_RATE: usize = 16_000;
pub const FRAME_SAMPLES: usize = 320;
pub const MAX_PACKET: usize = 1_276;
const MAX_QUEUED: usize = 12;
const TAPS: usize = 128;

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Levels {
    pub rms: f32,
    pub peak: f32,
    pub clipped: usize,
}

pub fn levels(pcm: &[i16]) -> Levels {
    if pcm.is_empty() { return Levels::default(); }
    let mut sum = 0.0f64;
    let mut peak = 0.0f32;
    let mut clipped = 0;
    for &v in pcm {
        let x = v as f32 / 32768.0;
        sum += f64::from(x) * f64::from(x);
        peak = peak.max(x.abs());
        if v == i16::MIN || v == i16::MAX { clipped += 1; }
    }
    Levels { rms: (sum / pcm.len() as f64).sqrt() as f32, peak, clipped }
}

// Echo adaptation needs RMS only. For a bounded voice frame each squared
// PCM16 value and their sum are exact integers (at most 320 * 2^30).
// Scaling by 2^-30 after summation is bit-identical to the old f64 loop.
fn rms_only(pcm: &[i16]) -> f32 {
    if pcm.is_empty() { return 0.0; }
    if pcm.len() <= FRAME_SAMPLES {
        let energy = pcm.iter().fold(0u64, |sum, &v| {
            let sample = i32::from(v);
            sum + (sample * sample) as u64
        });
        let normalized = energy as f64 / 1_073_741_824.0;
        return (normalized / pcm.len() as f64).sqrt() as f32;
    }
    // Preserve the generic reference semantics for any larger caller.
    let mut sum = 0.0f64;
    for &v in pcm {
        let x = v as f32 / 32768.0;
        sum += f64::from(x) * f64::from(x);
    }
    (sum / pcm.len() as f64).sqrt() as f32
}

pub fn test_tone(out: &mut [i16]) {
    // 440 Hz at a conservative 12% full-scale, with 20 ms edge ramps.
    let n = out.len();
    for (i, v) in out.iter_mut().enumerate() {
        let envelope = (i.min(n.saturating_sub(1+i)) as f32 / 320.0).clamp(0.0,1.0);
        let phase = std::f32::consts::TAU * 440.0 * i as f32 / SAMPLE_RATE as f32;
        *v = (phase.sin() * envelope * 0.12 * 32767.0).round() as i16;
    }
}

/// Lightweight aligned-reference NLMS reducer. Adaptation is intentionally
/// conservative during probable double-talk and never runs without a reference.
struct EchoReducer {
    history: [f32; TAPS],
    weights: [f32; TAPS],
    at: usize,
}
impl Default for EchoReducer {
    fn default() -> Self { Self { history: [0.0; TAPS], weights: [0.0; TAPS], at: 0 } }
}
impl EchoReducer {
    fn sample(&mut self, mic: f32, reference: f32, adapt: bool) -> f32 {
        self.history[self.at] = reference;
        let mut predicted = 0.0;
        let mut power = 0.0001;
        // Same newest-to-oldest order, split at the ring boundary once
        // instead of computing a circular index for every coefficient.
        let (before, after) = self.history.split_at(self.at + 1);
        let history = before.iter().rev().chain(after.iter().rev());
        if adapt {
            for (&weight, &x) in self.weights.iter().zip(history.clone()) {
                predicted += weight * x;
                power += x*x;
            }
        } else {
            // During double-talk or quiet reference, the coefficients are
            // frozen; only the prediction is needed. No power accumulation.
            for (&weight, &x) in self.weights.iter().zip(history.clone()) {
                predicted += weight * x;
            }
        }
        let error = (mic-predicted).clamp(-1.5,1.5);
        if adapt && power > 0.001 {
            let scale = 0.12 * error / power;
            for (weight, &x) in self.weights.iter_mut().zip(history) {
                *weight = (*weight + scale*x).clamp(-2.0,2.0);
            }
        }
        self.at = (self.at+1)%TAPS;
        error
    }
}

pub struct VoiceDsp {
    prev_x: f32,
    prev_y: f32,
    noise_floor: f32,
    gain: f32,
    gate: f32,
    echo: EchoReducer,
    has_reference: bool,
}
impl Default for VoiceDsp {
    fn default() -> Self {
        Self { prev_x:0.0, prev_y:0.0, noise_floor:0.003, gain:1.0, gate:1.0,
            echo:EchoReducer::default(), has_reference:false }
    }
}
impl VoiceDsp {
    pub fn process(&mut self, input: &[i16; FRAME_SAMPLES], reference: Option<&[i16; FRAME_SAMPLES]>,
        output: &mut [i16; FRAME_SAMPLES]) {
        // Reset adaptation when the platform removes its aligned reference.
        if reference.is_some() != self.has_reference {
            self.echo = EchoReducer::default();
            self.has_reference = reference.is_some();
        }
        let mut samples = [0.0f32; FRAME_SAMPLES];
        // Without an aligned reference adaptation is disabled. Avoid
        // an otherwise unused mic-level pass (including its square root).
        let adapt = reference.is_some_and(|r| {
            let reference_level = rms_only(r);
            reference_level > 0.008 && rms_only(input) < reference_level*1.5
        });
        let mut sum=0.0;
        for i in 0..FRAME_SAMPLES {
            let mut x = input[i] as f32 / 32768.0;
            if let Some(r)=reference {
                x=self.echo.sample(x,r[i] as f32/32768.0,adapt);
            }
            // DC and very-low-frequency rumble removal.
            let y = x-self.prev_x+0.98*self.prev_y;
            self.prev_x=x;
            self.prev_y=y;
            samples[i]=y;
            sum+=y*y;
        }
        let rms=(sum/FRAME_SAMPLES as f32).sqrt();
        if rms < self.noise_floor*2.0 || rms < 0.004 {
            self.noise_floor=(self.noise_floor*0.98+rms*0.02).clamp(0.001,0.02);
        }
        let threshold=(self.noise_floor*2.5).clamp(0.003,0.025);
        let gate_target=if rms<=threshold {0.20} else if rms>=threshold*2.0 {1.0}
            else {0.20+0.80*(rms-threshold)/threshold};
        let gain_target=if gate_target<0.8 {1.0} else {(0.12/rms.max(0.001)).clamp(0.65,3.0)};
        for (i,&x) in samples.iter().enumerate() {
            self.gain+=(gain_target-self.gain)*if gain_target<self.gain {0.008} else {0.0015};
            self.gate+=(gate_target-self.gate)*if gate_target>self.gate {0.02} else {0.003};
            let v=x*self.gain*self.gate;
            let a=v.abs();
            let limited=if a<=0.82 {v} else {v.signum()*(0.82+0.10*(a-0.82)/(a-0.72))};
            output[i]=(limited.clamp(-0.92,0.92)*32767.0).round() as i16;
        }
    }
}

#[derive(Debug,Clone,Copy,PartialEq,Eq)]
pub enum VoiceError { Codec, InvalidFrame, InvalidPacket }

#[derive(Clone)]
pub struct Packet {
    pub sequence: u32,
    pub len: usize,
    data: [u8; MAX_PACKET],
}
impl Packet {
    pub fn from_bytes(sequence:u32, data:&[u8])->Result<Self,VoiceError> {
        if data.is_empty()||data.len()>MAX_PACKET||sequence==u32::MAX {return Err(VoiceError::InvalidPacket)}
        let mut packet=Self{sequence,len:data.len(),data:[0;MAX_PACKET]};
        packet.data[..data.len()].copy_from_slice(data);
        Ok(packet)
    }
    pub fn bytes(&self)->&[u8] {&self.data[..self.len]}
}
pub struct VoiceEncoder {
    dsp: VoiceDsp,
    codec: OpusEncoder,
}
impl VoiceEncoder {
    pub fn new() -> Result<Self,VoiceError> {
        let mut codec=OpusEncoder::new(SAMPLE_RATE as i32,1,Application::Voip).map_err(|_|VoiceError::Codec)?;
        codec.bitrate_bps=16_000;
        codec.use_cbr=true;
        Ok(Self{dsp:VoiceDsp::default(),codec})
    }
    pub fn encode(&mut self,sequence:u32,input:&[i16;FRAME_SAMPLES],
        reference:Option<&[i16;FRAME_SAMPLES]>)->Result<Packet,VoiceError> {
        if sequence==u32::MAX {return Err(VoiceError::InvalidPacket)}
        let mut filtered=[0;FRAME_SAMPLES];
        self.dsp.process(input,reference,&mut filtered);
        let mut packet=Packet{sequence,len:0,data:[0;MAX_PACKET]};
        let len=self.codec.encode_i16(&filtered,FRAME_SAMPLES,&mut packet.data).map_err(|_|VoiceError::Codec)?;
        if len==0||len>MAX_PACKET {return Err(VoiceError::InvalidPacket)}
        packet.len=len;
        Ok(packet)
    }
}
pub struct VoiceDecoder {codec:OpusDecoder}
impl VoiceDecoder {
    pub fn new()->Result<Self,VoiceError> {
        Ok(Self{codec:OpusDecoder::new(SAMPLE_RATE as i32,1).map_err(|_|VoiceError::Codec)?})
    }
    pub fn decode(&mut self,packet:Option<&Packet>,out:&mut[i16;FRAME_SAMPLES])->Result<(),VoiceError> {
        let mut float=[0.0;FRAME_SAMPLES];
        let n=self.codec.decode(packet.map_or(&[],Packet::bytes),FRAME_SAMPLES,&mut float).map_err(|_|VoiceError::Codec)?;
        if n!=FRAME_SAMPLES {return Err(VoiceError::InvalidFrame)}
        for (dst,x) in out.iter_mut().zip(float) {
            if !x.is_finite(){return Err(VoiceError::Codec)}
            *dst=(x.clamp(-1.0,1.0)*32767.0).round() as i16;
        }
        Ok(())
    }
}

#[derive(Clone)]
pub enum Playout { Wait, Packet(Packet), Missing(u32), Exhausted }

/// Per-session bounded sequence queue. One tick per 20 ms. Rebuffering after
/// consecutive underruns increases the prefill target, never stores unbounded
/// audio and never replays a packet.
pub struct JitterBuffer {
    // One allocation per session, no per-packet tree nodes. Every accepted
    // sequence is within a window of MAX_QUEUED consecutive values, so its
    // modulo slot is unique until that sequence is played or discarded.
    queue:Box<[Option<Packet>;MAX_QUEUED]>,
    queued:usize,
    next:u32,
    target:usize,
    warmup:usize,
    started:bool,
    misses:usize,
    stable:usize,
}
impl JitterBuffer {
    pub fn new(first_sequence:u32)->Self{
        Self{queue:Box::new(std::array::from_fn(|_|None)),queued:0,next:first_sequence,target:3,warmup:0,started:false,misses:0,stable:0}
    }
    pub fn push(&mut self,p:Packet)->bool{
        let Some(distance)=p.sequence.checked_sub(self.next) else{return false};
        if distance>=MAX_QUEUED as u32 {
            if !self.started && self.queued==0 {self.next=p.sequence;self.warmup=0;} else {return false}
        }
        let slot=p.sequence as usize % MAX_QUEUED;
        if self.queued>=MAX_QUEUED||self.queue[slot].is_some(){return false}
        self.queue[slot]=Some(p);
        self.queued+=1;
        true
    }
    pub fn tick(&mut self)->Playout{
        if self.next==u32::MAX {return Playout::Exhausted}
        if !self.started {
            if self.queued==0{return Playout::Wait}
            self.warmup+=1;
            if self.queued<self.target && self.warmup<self.target {return Playout::Wait}
            self.started=true;self.warmup=0;
        }
        let seq=self.next;
        self.next+=1;
        let slot=seq as usize % MAX_QUEUED;
        // Only take the exact requested sequence, never a different packet.
        let packet=if self.queue[slot].as_ref().is_some_and(|p|p.sequence==seq) {
            self.queued-=1;
            self.queue[slot].take()
        } else {None};
        if let Some(packet)=packet {
            self.misses=0;
            self.stable+=1;
            if self.stable>=250{self.target=self.target.saturating_sub(1).max(3);self.stable=0;}
            Playout::Packet(packet)
        }
        else {
            self.stable=0;
            self.misses+=1;
            if self.misses>=2 {
                self.target=(self.target+1).min(6);
                self.started=false;self.warmup=0;self.misses=0;
            }
            Playout::Missing(seq)
        }
    }
    pub fn queued(&self)->usize {self.queued}
    pub fn target_frames(&self)->usize {self.target}
}

#[cfg(test)]mod tests {
    use super::*;
    #[test]
    fn adaptation_rms_matches_public_meter_bit_for_bit() {
        assert_eq!(rms_only(&[]).to_bits(), levels(&[]).rms.to_bits());
        let mut frame = [0i16; FRAME_SAMPLES];
        let mut seed = 29u32;
        for count in 0..=FRAME_SAMPLES {
            for value in &mut frame {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                *value = (seed >> 16) as i16;
            }
            assert_eq!(rms_only(&frame[..count]).to_bits(), levels(&frame[..count]).rms.to_bits());
        }
        for value in [i16::MIN, i16::MAX, -262, -1, 0, 1, 262] {
            frame.fill(value);
            assert_eq!(rms_only(&frame).to_bits(), levels(&frame).rms.to_bits());
        }
    }
    #[test]
    fn bounded_integer_energy_matches_original_meter_on_extreme_frames() {
        let mut pcm = [i16::MIN; FRAME_SAMPLES];
        for n in 0..=FRAME_SAMPLES {
            pcm[..n].fill(i16::MAX);
            assert_eq!(rms_only(&pcm).to_bits(), levels(&pcm).rms.to_bits());
            assert_eq!(rms_only(&pcm[..n]).to_bits(), levels(&pcm[..n]).rms.to_bits());
        }
        let larger = vec![i16::MIN; FRAME_SAMPLES + 1];
        assert_eq!(rms_only(&larger).to_bits(), levels(&larger).rms.to_bits());
    }
    fn sine(amp:f32,frame:usize)->[i16;FRAME_SAMPLES] {
        std::array::from_fn(|i|((std::f32::consts::TAU*440.0*(frame*FRAME_SAMPLES+i)as f32/SAMPLE_RATE as f32).sin()*amp*32767.0)as i16)
    }
    #[test]fn silence_dc_noise_and_limiting() {
        let mut dsp=VoiceDsp::default();let mut out=[0;FRAME_SAMPLES];
        for _ in 0..20{dsp.process(&[1000;FRAME_SAMPLES],None,&mut out)}
        assert!(levels(&out).rms<0.001);
        let quiet=sine(0.001,0);
        for _ in 0..20{dsp.process(&quiet,None,&mut out)}
        assert!(levels(&out).rms<levels(&quiet).rms);
        for i in 0..20{dsp.process(&sine(0.08,i),None,&mut out)}
        assert!(levels(&out).rms>0.04);
        for i in 0..20{dsp.process(&sine(1.0,i),None,&mut out)}
        assert!(levels(&out).peak<=0.93);
        assert_eq!(levels(&out).clipped,0);
    }
    // Test-only original modulo implementation to verify every coefficient,
    // prediction and adaptation update retains its exact floating-point bits.
    fn echo_reference(e: &mut EchoReducer, mic: f32, reference: f32, adapt: bool) -> f32 {
        e.history[e.at] = reference;
        let mut predicted = 0.0;
        let mut power = 0.0001;
        for i in 0..TAPS {
            let x = e.history[(e.at+TAPS-i)%TAPS];
            predicted += e.weights[i] * x;
            power += x*x;
        }
        let error = (mic-predicted).clamp(-1.5,1.5);
        if adapt && power > 0.001 {
            let scale = 0.12 * error / power;
            for i in 0..TAPS {
                let x = e.history[(e.at+TAPS-i)%TAPS];
                e.weights[i] = (e.weights[i] + scale*x).clamp(-2.0,2.0);
            }
        }
        e.at = (e.at+1)%TAPS;
        error
    }
    #[test]fn split_ring_matches_original_echo_at_every_wrap_position() {
        let mut a=EchoReducer::default();let mut b=EchoReducer::default();
        let mut rng=42u32;
        for i in 0..TAPS*32 {
            rng=rng.wrapping_mul(1664525).wrapping_add(1013904223);
            let reference=if i<TAPS*2 {0.0} else {(rng>>16) as i16 as f32/32768.0};
            rng=rng.wrapping_mul(1664525).wrapping_add(1013904223);
            let mic=(rng>>16) as i16 as f32/32768.0;
            let adapt=i%7!=0;
            assert_eq!(a.sample(mic,reference,adapt).to_bits(),echo_reference(&mut b,mic,reference,adapt).to_bits());
            assert_eq!(a.at,b.at);
            assert_eq!(a.history.map(f32::to_bits),b.history.map(f32::to_bits));
            assert_eq!(a.weights.map(f32::to_bits),b.weights.map(f32::to_bits));
        }
    }
    #[test]fn frozen_echo_prediction_matches_reference_during_sustained_double_talk() {
        let mut a=EchoReducer::default();
        let mut b=EchoReducer::default();
        let mut seed=53u32;
        for i in 0..TAPS*40 {
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            let reference=(seed>>16) as i16 as f32/32768.0*0.3;
            let adapt=i<TAPS*8||i>=TAPS*36;
            let mic=if adapt {reference*0.5}else{0.6-reference*0.5};
            let previous=a.weights.map(f32::to_bits);
            assert_eq!(a.sample(mic,reference,adapt).to_bits(),
                echo_reference(&mut b,mic,reference,adapt).to_bits());
            assert_eq!(a.weights.map(f32::to_bits),b.weights.map(f32::to_bits));
            if !adapt {assert_eq!(a.weights.map(f32::to_bits),previous);}
            assert_eq!(a.history.map(f32::to_bits),b.history.map(f32::to_bits));
            assert_eq!(a.at,b.at);
        }
    }
    #[test]fn absent_reference_remains_inactive_and_resets_previous_echo() {
        let mut dsp=VoiceDsp::default();let mut out=[0;FRAME_SAMPLES];
        let reference=sine(0.2,0);
        dsp.process(&reference,Some(&reference),&mut out);
        assert!(dsp.has_reference);
        dsp.process(&reference,None,&mut out);
        assert!(!dsp.has_reference);
        assert_eq!(dsp.echo.at,0);
        assert_eq!(dsp.echo.weights,[0.0;TAPS]);
        assert_eq!(dsp.echo.history,[0.0;TAPS]);
    }
    #[test]fn aligned_echo_reduces_residual() {
        let mut echo=EchoReducer::default();
        let mut state=1234567u32;
        let mut tail=0.0;
        for i in 0..6400 {
            state=state.wrapping_mul(1664525).wrapping_add(1013904223);
            let x=((state>>16)as i16 as f32/32768.0)*0.2;
            let e=echo.sample(x*0.6,x,true);
            if i>=6080{tail+=e*e}
        }
        assert!((tail/320.0f32).sqrt()<0.015);
    }
    #[test]fn tone_is_bounded_and_smooth() {
        let mut pcm=[0;9600];test_tone(&mut pcm);
        assert_eq!(pcm[0],0);assert_eq!(pcm[9599],0);
        assert!(levels(&pcm).peak>0.10&&levels(&pcm).peak<=0.121);
    }
    #[test]fn opus_roundtrip_and_loss() {
        let mut enc=VoiceEncoder::new().unwrap();let mut dec=VoiceDecoder::new().unwrap();
        let mut pcm=[0;FRAME_SAMPLES];
        for seq in 0..15{
            let packet=enc.encode(seq,&sine(0.2,seq as usize),None).unwrap();
            assert!(packet.len>0&&packet.len<=MAX_PACKET);
            dec.decode(Some(&packet),&mut pcm).unwrap();
        }
        assert!(levels(&pcm).rms>0.01);
        dec.decode(None,&mut pcm).unwrap();
        assert!(levels(&pcm).peak<=1.0);
        assert!(Packet::from_bytes(1,&[]).is_err());
        assert!(Packet::from_bytes(1,&[0;MAX_PACKET+1]).is_err());
    }
    use std::collections::BTreeMap;
    // Test-only original map implementation. Compare every admission and
    // playout decision, including internal adaptation counters.
    struct ReferenceJitter {
        queue:BTreeMap<u32,Packet>,
        next:u32,
        target:usize,
        warmup:usize,
        started:bool,
        misses:usize,
        stable:usize,
    }
    impl ReferenceJitter {
        pub fn new(first_sequence:u32)->Self{
            Self{queue:BTreeMap::new(),next:first_sequence,target:3,warmup:0,started:false,misses:0,stable:0}
        }
        pub fn push(&mut self,p:Packet)->bool{
            let Some(distance)=p.sequence.checked_sub(self.next) else{return false};
            if distance>=MAX_QUEUED as u32 {
                if !self.started && self.queue.is_empty() {self.next=p.sequence;self.warmup=0;} else {return false}
            }
            if self.queue.len()>=MAX_QUEUED||self.queue.contains_key(&p.sequence){return false}
            self.queue.insert(p.sequence,p);true
        }
        pub fn tick(&mut self)->Playout{
            if self.next==u32::MAX {return Playout::Exhausted}
            if !self.started {
                if self.queue.is_empty(){return Playout::Wait}
                self.warmup+=1;
                if self.queue.len()<self.target && self.warmup<self.target {return Playout::Wait}
                self.started=true;self.warmup=0;
            }
            let seq=self.next;
            self.next+=1;
            if let Some(packet)=self.queue.remove(&seq) {
                self.misses=0;
                self.stable+=1;
                if self.stable>=250{self.target=self.target.saturating_sub(1).max(3);self.stable=0;}
                Playout::Packet(packet)
            }
            else {
                self.stable=0;
                self.misses+=1;
                if self.misses>=2 {
                    self.target=(self.target+1).min(6);
                    self.started=false;self.warmup=0;self.misses=0;
                }
                Playout::Missing(seq)
            }
        }
        pub fn queued(&self)->usize {self.queue.len()}
        pub fn target_frames(&self)->usize {self.target}
    }
    
        fn playout_key(p:Playout)->(u8,u32,Vec<u8>){
        match p {
            Playout::Wait=>(0,0,vec![]),
            Playout::Packet(p)=>(1,p.sequence,p.bytes().to_vec()),
            Playout::Missing(seq)=>(2,seq,vec![]),
            Playout::Exhausted=>(3,0,vec![]),
        }
    }
    #[test]fn fixed_slots_match_map_across_reordering_loss_and_exhaustion(){
        let mut seed=31u64;
        for first in [0,100,u32::MAX-30,u32::MAX] {
            let mut a=JitterBuffer::new(first);
            let mut b=ReferenceJitter::new(first);
            for i in 0..6000 {
                seed=seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                if i%3==0 || seed%7==0 {
                    assert_eq!(playout_key(a.tick()),playout_key(b.tick()));
                } else {
                    let offset=((seed>>32)%30) as i32-5;
                    let seq=if offset<0 {a.next.saturating_sub((-offset) as u32)}
                        else {a.next.saturating_add(offset as u32)};
                    if let Ok(p)=Packet::from_bytes(seq,&[(seed>>24) as u8, (seed>>16) as u8]) {
                        assert_eq!(a.push(p.clone()),b.push(p));
                    }
                }
                assert_eq!(a.queued(),b.queued());
                assert_eq!(a.target_frames(),b.target_frames());
                assert_eq!((a.next,a.warmup,a.started,a.misses,a.stable),(b.next,b.warmup,b.started,b.misses,b.stable));
                for p in a.queue.iter().flatten() {
                    assert_eq!(b.queue.get(&p.sequence).map(Packet::bytes),Some(p.bytes()));
                }
            }
        }
    }
    #[test]fn exhausted_sequence_never_wraps_or_replays_slot(){
        let mut j=JitterBuffer::new(u32::MAX-1);
        assert!(j.push(Packet::from_bytes(u32::MAX-1,&[8]).unwrap()));
        assert!(matches!(j.tick(),Playout::Wait));
        assert!(matches!(j.tick(),Playout::Wait));
        assert!(matches!(j.tick(),Playout::Packet(p) if p.sequence==u32::MAX-1));
        assert!(matches!(j.tick(),Playout::Exhausted));
        assert!(!j.push(Packet::from_bytes(0,&[9]).unwrap()));
        assert_eq!(j.queued(),0);
    }
    #[test]fn stable_playout_reduces_future_prefill_without_dropping_voice(){
        let mut j=JitterBuffer::new(0);
        let p=|seq|Packet::from_bytes(seq,&[1]).unwrap();
        for seq in 0..3{assert!(j.push(p(seq)))}
        for _ in 0..3{assert!(matches!(j.tick(),Playout::Packet(_)))}
        assert!(matches!(j.tick(),Playout::Missing(3)));
        assert!(matches!(j.tick(),Playout::Missing(4)));
        assert_eq!(j.target_frames(),4);
        for seq in 5..9{assert!(j.push(p(seq)))}
        for seq in 5..255{
            assert!(matches!(j.tick(),Playout::Packet(x) if x.sequence==seq));
            assert!(j.push(p(seq+4)));
        }
        assert_eq!(j.target_frames(),3);
        assert_eq!(j.queued(),4);
    }
    #[test]fn jitter_reorders_deduplicates_and_bounds() {
        let mut j=JitterBuffer::new(0);
        let p=|seq|Packet::from_bytes(seq,&[1]).unwrap();
        assert!(j.push(p(1)));assert!(!j.push(p(1)));assert!(!j.push(p(12)));
        assert!(matches!(j.tick(),Playout::Wait));assert!(j.push(p(0)));assert!(j.push(p(2)));
        for seq in 0..3 {assert!(matches!(j.tick(),Playout::Packet(x) if x.sequence==seq))}
        assert!(!j.push(p(1)));
        assert!(matches!(j.tick(),Playout::Missing(3)));
        assert!(matches!(j.tick(),Playout::Missing(4)));
        assert_eq!(j.target_frames(),4);
        assert!(matches!(j.tick(),Playout::Wait));
        for seq in 5..17{assert!(j.push(p(seq)))}
        assert_eq!(j.queued(),12);
        assert!(!j.push(p(17)));
        assert!(matches!(j.tick(),Playout::Packet(x) if x.sequence==5));
        let mut stalled=JitterBuffer::new(0);assert!(stalled.push(p(30)));assert!(!stalled.push(p(29)));assert_eq!(stalled.queued(),1);
    }
}
