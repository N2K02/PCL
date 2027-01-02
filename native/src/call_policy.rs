// Rust policy; Android owns actual Telecom objects and verifies call tokens.
fn decide(op:i32,a:i32,b:i32,flags:i32,start:i64,now:i64,window:i64)->Option<bool>{
 if !(0..=3).contains(&flags){return None}
 match op {
  0 if (0..=5).contains(&a)&&(0..=4).contains(&b)&&flags==0=>Some(match a{1|2=>b==1,3=>b==2,4|5=>b==0,_=>false}),
  1 if (0..=5).contains(&a)&&(0..=4).contains(&b)=>Some(flags&2!=0&&b==2&&((flags&1!=0&&a==1)||(matches!(a,4|5)&&start>0&&now>=start&&now-start<window))),
  2 if (0..=4).contains(&a)&&(0..=4).contains(&b)&&flags==0=>Some(a==2&&b==1),
  3 if a==0&&b==0=>Some(flags!=0),
  4 if (0..=4).contains(&a)&&(0..=4).contains(&b)&&flags<=1=>Some(b!=4&&a!=0&&(b==0||a==1&&b==2||a==2&&b==1&&flags==0)),
  _=>None
 }
}
#[unsafe(no_mangle)]pub extern "C" fn call_policy_decide(op:i32,a:i32,b:i32,flags:i32,start:i64,now:i64,window:i64)->i32{
 decide(op,a,b,flags,start,now,window).map_or(-1,|v|v as i32)
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn command_matrix(){for cmd in 0..=5{for state in 0..=4{
 assert_eq!(decide(0,cmd,state,0,0,0,0),Some(matches!((cmd,state),(1|2,1)|(3,2)|(4|5,0))));}}}
 #[test]fn ownership(){for f in 0..=3{for c in 0..=5{for s in 0..=4{
 assert_eq!(decide(1,c,s,f,1,2,10),Some(f&2!=0&&s==2&&(c==1&&f&1!=0||matches!(c,4|5))));}}}
 for (a,b,w,e) in [(0,1,10,false),(1,0,10,false),(1,11,10,false),(1,10,10,true),(1,i64::MAX,i64::MAX,true),(1,1,0,false)]{assert_eq!(decide(1,4,2,2,a,b,w),Some(e));}}
 #[test]fn concurrency(){for a in 0..=4{for b in 0..=4{assert_eq!(decide(2,a,b,0,0,0,0),Some(a==2&&b==1));for f in 0..=1{assert_eq!(decide(4,a,b,f,0,0,0),Some(b!=4&&a!=0&&(b==0||a==1&&b==2||a==2&&b==1&&f==0)));}}}for f in 0..=3{assert_eq!(decide(3,0,0,f,0,0,0),Some(f!=0));}assert_eq!(decide(99,0,0,0,0,0,0),None);assert_eq!(decide(0,99,0,0,0,0,0),None);}
}
