//! Stateful two-way voice transport. Encrypted RFCOMM owns authentication;
//! each voice packet additionally belongs to one explicitly negotiated call lease.
use pcl_voice_engine::{VoiceEncoder,VoiceDecoder,JitterBuffer,Packet,Playout,FRAME_SAMPLES,MAX_PACKET};
use std::{slice,panic::{catch_unwind,AssertUnwindSafe}};
const HEADER:usize=12;
const MAX_WIRE:usize=HEADER+MAX_PACKET;
struct Duplex {
    poisoned:bool,
    lease:u64,
    seq:u32,
    encoder:VoiceEncoder,
    decoder:VoiceDecoder,
    jitter:JitterBuffer,
}
impl Duplex {
    fn new(lease:u64)->Option<Self>{
        if lease==0{return None}
        Some(Self{poisoned:false,lease,seq:0,encoder:VoiceEncoder::new().ok()?,decoder:VoiceDecoder::new().ok()?,jitter:JitterBuffer::new(0)})
    }
    fn encode(&mut self,pcm:&[i16;FRAME_SAMPLES],out:&mut[u8])->Option<usize>{
        if self.seq==u32::MAX||out.len()<MAX_WIRE{return None}
        let packet=self.encoder.encode(self.seq,pcm,None).ok()?;
        self.seq+=1;
        out[..8].copy_from_slice(&self.lease.to_be_bytes());
        out[8..12].copy_from_slice(&packet.sequence.to_be_bytes());
        out[12..12+packet.len].copy_from_slice(packet.bytes());
        Some(HEADER+packet.len)
    }
    fn push(&mut self,wire:&[u8])->bool{
        if !(HEADER+1..=MAX_WIRE).contains(&wire.len()){return false}
        let Some(lease)=wire[..8].try_into().ok().map(u64::from_be_bytes) else{return false};
        if lease!=self.lease{return false}
        let Some(seq)=wire[8..12].try_into().ok().map(u32::from_be_bytes)else{return false};
        Packet::from_bytes(seq,&wire[12..]).ok().is_some_and(|p|self.jitter.push(p))
    }
    fn render(&mut self,out:&mut[i16;FRAME_SAMPLES])->i32{
        match self.jitter.tick(){
            Playout::Wait=>{out.fill(0);0}
            Playout::Packet(p)=>if self.decoder.decode(Some(&p),out).is_ok(){1}else{out.fill(0);-1},
            Playout::Missing(_)=>if self.decoder.decode(None,out).is_ok(){2}else{out.fill(0);-1},
            Playout::Exhausted=>{out.fill(0);-1}
        }
    }
}
// A panic must never cross the C/JNI boundary. A poisoned codec instance
// cannot process another frame; the managed owner closes it after failure.
fn contain<T>(stream:&mut Duplex, failure:T, op:impl FnOnce(&mut Duplex)->T)->T{
    if stream.poisoned{return failure}
    match catch_unwind(AssertUnwindSafe(||op(stream))){
        Ok(value)=>value,
        Err(_)=>{stream.poisoned=true;failure}
    }
}
#[unsafe(no_mangle)]pub extern "C" fn voice_stream_new(lease:i64)->*mut std::ffi::c_void{
    if lease<=0{return std::ptr::null_mut()}
    catch_unwind(AssertUnwindSafe(||Duplex::new(lease as u64)
        .map_or(std::ptr::null_mut(),|x|Box::into_raw(Box::new(x)).cast())))
        .unwrap_or(std::ptr::null_mut())
}
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_stream_close(p:*mut std::ffi::c_void){
    if !p.is_null(){let _=catch_unwind(AssertUnwindSafe(||drop(unsafe{Box::from_raw(p.cast::<Duplex>())})));}
}
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_stream_encode(p:*mut std::ffi::c_void,pcm:*const i16,out:*mut u8)->i32{
    if p.is_null()||pcm.is_null()||out.is_null(){return -1}
    contain(unsafe{&mut *p.cast::<Duplex>()},-1,|x|{
        let a=unsafe{&*pcm.cast::<[i16;FRAME_SAMPLES]>()};
        x.encode(a,unsafe{slice::from_raw_parts_mut(out,MAX_WIRE)}).map_or(-1,|n|n as i32)
    })
}
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_stream_push(p:*mut std::ffi::c_void,wire:*const u8,n:usize)->i32{
    if p.is_null()||wire.is_null()||!(HEADER+1..=MAX_WIRE).contains(&n){return 0}
    contain(unsafe{&mut *p.cast::<Duplex>()},0,|x|x.push(unsafe{slice::from_raw_parts(wire,n)}) as i32)
}
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_stream_render(p:*mut std::ffi::c_void,out:*mut i16)->i32{
    if p.is_null()||out.is_null(){return -1}
    let result=contain(unsafe{&mut *p.cast::<Duplex>()},-1,|x|
        x.render(unsafe{&mut *out.cast::<[i16;FRAME_SAMPLES]>()}));
    if result<0{unsafe{&mut *out.cast::<[i16;FRAME_SAMPLES]>()}.fill(0);}
    result
}
#[cfg(test)]mod tests{
    use super::*;
    use pcl_secure_transport::{Session,HANDSHAKE_BYTES};
    use pcl_voice_engine::{levels,test_tone};
    #[test]fn panic_is_contained_and_stream_is_permanently_poisoned(){
        let mut stream=Duplex::new(1).unwrap();
        assert_eq!(contain(&mut stream,-1,|_|panic!("synthetic codec failure")),-1);
        assert!(stream.poisoned);
        assert_eq!(contain(&mut stream,-1,|_|99),-1);
    }
    #[test]fn two_way_encrypted_streams(){
        let mut a=Duplex::new(71).unwrap();let mut b=Duplex::new(71).unwrap();
        let mut ea=Session::new(true,[7;32]).unwrap();let mut eb=Session::new(false,[7;32]).unwrap();
        let mut h=[0;HANDSHAKE_BYTES];
        ea.write_handshake(&mut h).unwrap();eb.read_handshake(&h).unwrap();
        eb.write_handshake(&mut h).unwrap();ea.read_handshake(&h).unwrap();
        let mut source=[0;9600];test_tone(&mut source);
        let mut out_a=[0;FRAME_SAMPLES];let mut out_b=[0;FRAME_SAMPLES];
        let mut peak_a=0.0f32;let mut peak_b=0.0f32;
        for chunk in source.chunks_exact(FRAME_SAMPLES){
            let pcm:&[i16;FRAME_SAMPLES]=chunk.try_into().unwrap();
            for (encoder,decoder,tx,rx) in [(&mut a,&mut b,&mut ea,&mut eb)]{
                let mut w=[0;MAX_WIRE];let n=encoder.encode(pcm,&mut w).unwrap();
                let mut encrypted=[0;MAX_WIRE+16];let len=tx.seal(&w[..n],&mut encrypted).unwrap();
                let mut decoded=[0;MAX_WIRE];let len=rx.open(&encrypted[..len],&mut decoded).unwrap();
                assert!(decoder.push(&decoded[..len]));assert!(!decoder.push(&decoded[..len]));
            }
            let mut w=[0;MAX_WIRE];let n=b.encode(pcm,&mut w).unwrap();
            let mut encrypted=[0;MAX_WIRE+16];let len=eb.seal(&w[..n],&mut encrypted).unwrap();
            let mut decoded=[0;MAX_WIRE];let len=ea.open(&encrypted[..len],&mut decoded).unwrap();
            assert!(a.push(&decoded[..len]));
            assert!(a.render(&mut out_a)>=0);assert!(b.render(&mut out_b)>=0);
            peak_a=peak_a.max(levels(&out_a).peak);peak_b=peak_b.max(levels(&out_b).peak);
        }
        assert!(peak_a>0.01&&peak_b>0.01);
        let mut wrong=Duplex::new(72).unwrap();let mut w=[0;MAX_WIRE];
        let n=a.encode(&[0;FRAME_SAMPLES],&mut w).unwrap();assert!(!wrong.push(&w[..n]));
        assert!(!b.push(&w[..12]));
    }
}
