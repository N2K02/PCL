// JNI owns each Session exclusively. The Java wrapper serializes every native
// call and frees the handle exactly once, outside any blocking socket operation.
use pcl_secure_transport::{Session,HANDSHAKE_BYTES,MAX_PLAINTEXT,MAX_RECORD};
use std::slice;

#[unsafe(no_mangle)]
pub unsafe extern "C" fn secure_session_new(secret:*const u8,initiator:i32)->*mut Session {
 if secret.is_null() || !(0..=1).contains(&initiator) {return std::ptr::null_mut()}
 let mut key=[0u8;32];
 key.copy_from_slice(unsafe{slice::from_raw_parts(secret,32)});
 match Session::new(initiator==1,key) {
  Ok(s)=>Box::into_raw(Box::new(s)),
  Err(_)=>std::ptr::null_mut(),
 }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn secure_session_step(handle:*mut Session,op:i32,input:*const u8,n:usize,output:*mut u8,m:usize)->i32 {
 if handle.is_null() || n>MAX_RECORD || m>MAX_RECORD || (n>0&&input.is_null()) || (m>0&&output.is_null()){return -1}
 // Java validates exact non-overlapping array shapes before calling.
 let input=if n==0 {&[]} else {unsafe{slice::from_raw_parts(input,n)}};
 let out=if m==0 {&mut []} else {unsafe{slice::from_raw_parts_mut(output,m)}};
 let s=unsafe{&mut *handle};
 let result=match op {
  0 if n==0&&m==HANDSHAKE_BYTES=> {
   let buf:&mut [u8;HANDSHAKE_BYTES]=match out.try_into(){Ok(v)=>v,Err(_)=>return -1};
   s.write_handshake(buf).map(|_|HANDSHAKE_BYTES)
  }
  1 if n==HANDSHAKE_BYTES&&m==0=>s.read_handshake(input).map(|_|0),
  2 if (1..=MAX_PLAINTEXT).contains(&n)&&m==n+16=>s.seal(input,out),
  3 if (17..=MAX_RECORD).contains(&n)&&m==n-16=>s.open(input,out),
  _=>return -1,
 };
 result.map_or(-1,|v|v as i32)
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn secure_session_free(handle:*mut Session) {
 if !handle.is_null(){drop(unsafe{Box::from_raw(handle)})}
}
