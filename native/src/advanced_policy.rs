// Stable action and capability ABI. The Android bridge supplies live call state
// and account eligibility; no action is authorized solely by a peer snapshot.
// states: 1 active, 2 held, 3 ringing, 4 dialing/connecting, 0 other.
// capability bits: 1 hold, 2 merge conference, 4 swap conference, 8 conferenceable,
// 16 a separate active call on the same account.
const HOLD:i32=1;
const MERGE:i32=2;
const SWAP:i32=4;
const CONFERENCEABLE:i32=8;
const OTHER_ACTIVE:i32=16;
fn actions(state:i32,caps:i32,eligible:i32)->i32 {
 if eligible!=1 || !(0..=4).contains(&state) || caps<0 || caps&!31!=0 {return 0}
 match state {
  1 => (if caps&HOLD!=0 {1}else{0}) | (if caps&(MERGE|CONFERENCEABLE)!=0 {8}else{0}) |
       (if caps&SWAP!=0 {4}else{0}) | 16 | 32,
  2 => (if caps&HOLD!=0 {if caps&OTHER_ACTIVE!=0 {4}else{2}}else{0}) | 32,
  3 => 64|32,
  4 => 32,
  _ => 0,
 }
}
#[unsafe(no_mangle)]
pub extern "C" fn advanced_policy(op:i32,state:i32,caps:i32,eligible:i32,argument:i32)->i32 {
 let mask=actions(state,caps,eligible);
 match op {
  0=>mask,
  1 if matches!(argument,1|2|4|8|16|32|64)=>((mask&argument)!=0)as i32,
  2=>((48..=57).contains(&argument)||argument==42||argument==35)as i32,
  // Voice graph: state, complete call count, SIM/role eligibility,
  // and a verified non-conference top-level identity (argument).
  3=>(state==1&&caps==1&&eligible==1&&argument==1)as i32,
  _=>0
 }
}
// The sender emits decimal ASCII only. Reject overflow, alternate numeral
// scripts and ambiguous signs rather than accepting noncanonical wire input.
fn decimal(units:&[u16])->Option<i64>{
 if units.is_empty()||units.len()>19{return None}
 if units.len()>1&&units[0]==48{return None}
 let mut n=0i64;
 for &c in units{
  if !(48..=57).contains(&c){return None}
  n=n.checked_mul(10)?.checked_add(i64::from(c-48))?;
 }
 Some(n)
}
const SNAPSHOT_WORDS:usize=25;
fn snapshot(revision:&[u16],body:&[u16],out:&mut[i64;SNAPSHOT_WORDS])->Option<usize>{
 let rev=decimal(revision)?;
 if rev==0||body.len()>512{return None}
 out[0]=rev;
 if body.is_empty(){return Some(1)}
 let mut used=1;
 for row in body.split(|&x|x==59){
  if used+3>out.len(){return None}
  let mut fields=row.split(|&x|x==44);
  let id=decimal(fields.next()?)?;
  let state=decimal(fields.next()?)?;
  let mask=decimal(fields.next()?)?;
  if fields.next().is_some()||id==0||!(1..=4).contains(&state)||!(0..=127).contains(&mask){return None}
  if out[1..used].chunks_exact(3).any(|x|x[0]==id){return None}
  out[used..used+3].copy_from_slice(&[id,state,mask]);
  used+=3;
 }
 Some(used)
}
// The JNI caller provides independent fixed-size buffers. On error no
// partially decoded record may cross back into the app.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn advanced_snapshot(rev:*const u16,rn:usize,body:*const u16,bn:usize,out:*mut i64)->i32{
 if rev.is_null()||body.is_null()||out.is_null()||rn==0||rn>19||bn>512{return -1}
 let revision=unsafe{std::slice::from_raw_parts(rev,rn)};
 let content=unsafe{std::slice::from_raw_parts(body,bn)};
 let mut decoded=[0i64;SNAPSHOT_WORDS];
 let Some(n)=snapshot(revision,content,&mut decoded) else{return -1};
 let target=unsafe{std::slice::from_raw_parts_mut(out,SNAPSHOT_WORDS)};
 target[..n].copy_from_slice(&decoded[..n]);
 n as i32
}
#[cfg(test)]mod tests {
 use super::*;
 #[test]fn wire_snapshot_limits_and_no_partial_result(){
  let units=|s:&str|s.encode_utf16().collect::<Vec<_>>();
  let mut out=[0;SNAPSHOT_WORDS];
  assert_eq!(snapshot(&units("1"),&[],&mut out),Some(1));
  assert_eq!(snapshot(&units("9223372036854775807"),&units("9223372036854775807,4,127;1,1,0"),&mut out),Some(7));
  assert_eq!(&out[..7],&[i64::MAX,i64::MAX,4,127,1,1,0]);
  let max=(1..=8).map(|i|format!("{i},1,127")).collect::<Vec<_>>().join(";");
  assert_eq!(snapshot(&units("1"),&units(&max),&mut out),Some(25));
  for bad in ["0,1,1","1,0,1","1,5,1","1,1,128","1,1,-1","1,1,1;1,2,3","1,1","1,1,1,0","1,1,1;",";1,1,1","１,1,1","+1,1,1","01,1,1","1,1,00","9223372036854775808,1,1"]{
   assert_eq!(snapshot(&units("1"),&units(bad),&mut out),None,"{bad}");
  }
  assert_eq!(snapshot(&units("1"),&units(&(max+";9,1,1")),&mut out),None);
  for rev in ["0","+1","01","9223372036854775808","１",""]{assert_eq!(snapshot(&units(rev),&[],&mut out),None);}
  let mut output=[99i64;SNAPSHOT_WORDS];
  let rev=units("1");let bad=units("1,1,1;1,2,2");
  assert_eq!(unsafe{advanced_snapshot(rev.as_ptr(),rev.len(),bad.as_ptr(),bad.len(),output.as_mut_ptr())},-1);
  assert_eq!(output,[99;SNAPSHOT_WORDS]);
 }
 #[test]fn capability_matrix(){
  for state in 0..=4 {for caps in 0..=31 {
   assert_eq!(actions(state,caps,0),0);
   let m=actions(state,caps,1);
   assert_eq!(m&1!=0,state==1&&caps&1!=0);
   assert_eq!(m&2!=0,state==2&&caps&1!=0&&caps&16==0);
   assert_eq!(m&4!=0,state==1&&caps&4!=0||state==2&&caps&17==17);
   assert_eq!(m&8!=0,state==1&&caps&10!=0);
   assert_eq!(m&16!=0,state==1);
   assert_eq!(m&32!=0,state!=0);
   assert_eq!(m&64!=0,state==3);
  }}
 }
 #[test]fn voice_graph_requires_exactly_one_eligible_non_conference_active_call(){
  for state in 0..=5 {for count in 0..=9 {for eligible in -1..=2 {for topology in -1..=2 {
   assert_eq!(advanced_policy(3,state,count,eligible,topology),
    (state==1&&count==1&&eligible==1&&topology==1)as i32);
  }}}}
 }
 #[test]fn invalid_and_digits(){
  assert_eq!(actions(9,31,1),0);assert_eq!(actions(1,32,1),0);
  for d in 0..128 {assert_eq!(advanced_policy(2,0,0,0,d),((48..=57).contains(&d)||d==42||d==35)as i32);}
  assert_eq!(advanced_policy(1,1,31,1,3),0);
 }
}
