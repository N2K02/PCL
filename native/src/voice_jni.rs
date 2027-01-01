use pcl_voice_engine::{levels,test_tone,VoiceEncoder,VoiceDecoder,FRAME_SAMPLES,SAMPLE_RATE};
use std::{slice,panic::{catch_unwind,AssertUnwindSafe}};
const LIMIT:usize=32_000;
const METRICS:usize=7;
fn loopback(input:&[i16],out:&mut[i16],metrics:&mut[f32])->bool {
 if input.len()!=out.len()||input.len()<FRAME_SAMPLES||input.len()>LIMIT||input.len()%FRAME_SAMPLES!=0||metrics.len()!=METRICS{return false}
 let Ok(mut encoder)=VoiceEncoder::new() else{return false};
 let Ok(mut decoder)=VoiceDecoder::new() else{return false};
 let mut bytes=0usize;
 for (seq,(src,dst)) in input.chunks_exact(FRAME_SAMPLES).zip(out.chunks_exact_mut(FRAME_SAMPLES)).enumerate(){
  let Ok(src):Result<&[i16;FRAME_SAMPLES],_>=src.try_into() else{return false};
  let Ok(dst):Result<&mut[i16;FRAME_SAMPLES],_>=dst.try_into() else{return false};
  let Ok(packet)=encoder.encode(seq as u32,src,None) else{return false};
  bytes+=packet.len;
  if decoder.decode(Some(&packet),dst).is_err(){return false}
 }
 let a=levels(input);let b=levels(out);
 metrics.copy_from_slice(&[a.rms,a.peak,a.clipped as f32,b.rms,b.peak,b.clipped as f32,
  bytes as f32*8.0*SAMPLE_RATE as f32/input.len() as f32/1000.0]);
 true
}
// JNI supplies independent arrays of verified lengths for this synchronous call.
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_loopback(input:*const i16,n:usize,out:*mut i16,metrics:*mut f32)->i32{
 if input.is_null()||out.is_null()||metrics.is_null()||n>LIMIT||n<FRAME_SAMPLES||n%FRAME_SAMPLES!=0{return 0}
 catch_unwind(AssertUnwindSafe(||loopback(unsafe{slice::from_raw_parts(input,n)},
  unsafe{slice::from_raw_parts_mut(out,n)},unsafe{slice::from_raw_parts_mut(metrics,METRICS)})))
  .unwrap_or(false) as i32
}
#[unsafe(no_mangle)]pub unsafe extern "C" fn voice_tone(out:*mut i16,n:usize)->i32{
 if out.is_null()||!(FRAME_SAMPLES..=LIMIT).contains(&n)||n%FRAME_SAMPLES!=0{return 0}
 catch_unwind(AssertUnwindSafe(||test_tone(unsafe{slice::from_raw_parts_mut(out,n)}))).is_ok() as i32
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn actual_codec_path_and_metrics(){let mut a=[0;9600];test_tone(&mut a);let mut b=[0;9600];let mut m=[0.;METRICS];assert!(loopback(&a,&mut b,&mut m));assert!(m[0]>0.05&&m[1]<0.13&&m[2]==0.0&&m[3]>0.01&&m[4]<=1.0&&m[6]>0.0);assert!(!loopback(&a[..319],&mut b,&mut m));}
}
