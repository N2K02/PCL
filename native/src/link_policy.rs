// Link scheduling and manual peer probe; elapsed times are monotonic milliseconds.
pub(crate) fn next_delay(previous:i64,reset:i32)->i64 {
 if !(3000..=30000).contains(&previous)||!(0..=1).contains(&reset){return -1}
 if reset==1 {3000} else {(previous*2).min(30000)}
}
fn round_trip(expected:i64,received:i64,started:i64,now:i64)->i64 {
 if expected<=0||received!=expected||started<0||now<started{return -1}
 let elapsed=now-started;
 if elapsed>=5000 {-1} else {elapsed}
}
#[unsafe(no_mangle)]pub extern "C" fn link_policy(op:i32,a:i64,b:i64,c:i64,d:i64)->i64{
 match op {
  0 if b==0||b==1=>next_delay(a,b as i32),
  1=>round_trip(a,b,c,d),
  2 if a>=0=>if a==0{2}else{1},
  3 if a>=0&&b>=0=>((a>=b)&&(a-b>=1000)) as i64,
  _=>-1,
 }
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn backoff(){assert_eq!(next_delay(3000,0),6000);assert_eq!(next_delay(24000,0),30000);assert_eq!(next_delay(30000,1),3000);assert_eq!(next_delay(-1,0),-1);}
 #[test]fn probe(){assert_eq!(round_trip(7,7,100,100),0);assert_eq!(round_trip(7,7,100,5099),4999);assert_eq!(round_trip(7,7,100,5100),-1);assert_eq!(round_trip(7,8,100,101),-1);assert_eq!(round_trip(0,0,100,101),-1);assert_eq!(round_trip(7,7,100,99),-1);assert_eq!(round_trip(7,7,i64::MAX-1,i64::MAX),1);}
 #[test]fn batches_and_rate(){assert_eq!(link_policy(2,0,0,0,0),2);assert_eq!(link_policy(2,1,0,0,0),1);assert_eq!(link_policy(2,-1,0,0,0),-1);assert_eq!(link_policy(3,999,0,0,0),0);assert_eq!(link_policy(3,1000,0,0,0),1);assert_eq!(link_policy(3,0,1000,0,0),0);}
}
