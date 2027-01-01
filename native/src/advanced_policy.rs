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
#[cfg(test)]mod tests {
 use super::*;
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
