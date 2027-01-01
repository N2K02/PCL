#![cfg_attr(not(test), no_std)]
// No runtime, allocator, or third-party dependencies are needed by this bounded kernel.
#[cfg(not(test))]
unsafe extern "C" { fn abort() -> !; }
#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! { unsafe { abort() } }

const LIMIT:usize=8_000_000;
const MAX_ROWS:usize=100_000;
// ASCII fast path. A Unicode code unit always triggers the existing complete
// Kotlin implementation; offsets are UTF-16, never decoded or retained here.
fn scan_rows(s: &[u16], mut row: impl FnMut(usize, usize, usize)) -> Option<i32> {
    if s.len() > LIMIT { return None; }
    let (mut start, mut split, mut digit, mut count) = (0, None, false, 0);
    for (i, &x) in s.iter().enumerate() {
        if x > 127 { return None; }
        match x {
            10 => {
                if let Some(tab) = split { if digit { count += 1; row(start,tab,i); } }
                start = i + 1; split = None; digit = false;
            }
            9 if split.is_none() => split = Some(i),
            48..=57 if split.is_some() => digit = true,
            _ => {}
        }
    }
    if let Some(tab) = split { if digit { count += 1; row(start,tab,s.len()); } }
    Some(count)
}

fn count_rows(s:&[u16])->Option<i32>{ scan_rows(s,|_,_,_|{}) }

fn contact_offsets(s: &[u16], out: &mut [i32]) -> bool {
    if out.len()%3 != 0 || out.len()/3 > MAX_ROWS { return false; }
    let mut i = 0;
    // JNI counted this immutable String before allocating output. Recheck bounds
    // and actual count in the second pass; an invalid result is never returned.
    scan_rows(s, |start, tab, end| {
        if let Some(row) = out.get_mut(i..i+3) {
            row[0] = start as i32; row[1] = tab as i32; row[2] = end as i32;
        }
        i += 3;
    }).is_some() && i == out.len()
}

// SAFETY: verified JNI UTF-16 array length, read-only for callback lifetime.
#[unsafe(no_mangle)] pub unsafe extern "C" fn contact_count(p:*const u16,n:usize)->i32{
 if n>LIMIT || p.is_null(){return -1}
 count_rows(unsafe{core::slice::from_raw_parts(p,n)}).unwrap_or(-1)
}

// SAFETY: JNI passes separate typed, bounded String and IntArray buffers,
// releases both before returning; no pointer is retained.
#[unsafe(no_mangle)] pub unsafe extern "C" fn contact_row_offsets(p:*const u16,n:usize,out:*mut i32,total:usize)->i32 {
    if n>LIMIT || p.is_null() || out.is_null() || total>MAX_ROWS*3 {return 0}
    contact_offsets(unsafe{core::slice::from_raw_parts(p,n)},unsafe{core::slice::from_raw_parts_mut(out,total)}) as i32
}

#[cfg(test)]mod tests{use super::*;fn c(s:&str)->Option<i32>{count_rows(&s.encode_utf16().collect::<Vec<_>>())}
#[test]fn rows(){assert_eq!(c("a\t1\nno\n9\tfoo\nx\t\t5"),Some(2));assert_eq!(c("123\nabc\t\n"),Some(0));assert_eq!(c("\t9\n\n\t0\n"),Some(2));assert_eq!(c(""),Some(0));}
#[test]fn rejected(){assert_eq!(c("N\t١"),None);assert_eq!(c("é\t123"),None);assert_eq!(unsafe{contact_count(std::ptr::null(),1)},-1);}
#[test]fn offsets() {
    let data:Vec<u16>="a\t1\nignore\tx\n\t\t3".encode_utf16().collect();
    let mut result=[-1;6];assert!(contact_offsets(&data,&mut result));assert_eq!(result,[0,1,3,13,13,16]);
    let mut wrong=[77;3];assert!(!contact_offsets(&data,&mut wrong));
    let data:Vec<u16>="a\t١".encode_utf16().collect();assert!(!contact_offsets(&data,&mut wrong));
}
}

// Bounded model score batch; no names/numbers or Android calendar information crosses JNI.
// Fields per row: ageHours, wrapped hour distance, same-day-kind weight, type id, completed flag.
const CALL_LIMIT:usize=100;
const FIELDS:usize=5;
#[link(name="m")]
unsafe extern "C" { fn exp(x:f64)->f64; fn pow(x:f64,y:f64)->f64; }
fn feature_score(row:&[f64])->Option<f64>{
 let age=row[0];let distance=row[1];let day=row[2];let kind=row[3];let completed=row[4];
 if !age.is_finite()||age<0.0||!distance.is_finite()||!(0.0..=12.0).contains(&distance)
   ||!(day==1.0||day==0.4)||!(completed==0.0||completed==1.0){return None}
 let weight=if kind==0.0{1.0}else if kind==1.0{0.5}else if kind==2.0{0.2}else if kind==3.0{0.0}else{return None};
 // Platform libm matches the existing mathematical model; caller retains precise Kotlin tie fallback.
 let same=unsafe{exp(-(distance*distance)/(2.0*1.5*1.5))};
 let decay=unsafe{pow(0.5,age/24.0/14.0)};
 Some(weight*decay*(0.25+0.75*same*day))
}
fn score_groups(features:&[f64],ends:&[i32],newest:&[i32],out:&mut [f64])->bool{
 if features.is_empty()||features.len()%FIELDS!=0||features.len()>CALL_LIMIT*FIELDS||ends.is_empty()
   ||ends.len()>CALL_LIMIT||newest.len()!=ends.len()||out.len()!=ends.len(){return false}
 let n=features.len()/FIELDS;
 let mut start=0usize;
 for i in 0..ends.len(){
  let end=ends[i];let recent=newest[i];
  if end<=start as i32||end>n as i32||recent<start as i32||recent>=end{return false}
  let mut score=0.0;
  for k in start..end as usize {
   let Some(v)=feature_score(&features[k*FIELDS..(k+1)*FIELDS])else{return false};
   score+=v;
  }
  let latest=&features[recent as usize*FIELDS..(recent as usize+1)*FIELDS];
  if latest[3]==2.0&&latest[0]<24.0 {score+=5.0*unsafe{pow(0.5,latest[0]/6.0)};}
  else if (latest[3]==0.0||latest[3]==1.0)&&latest[4]==1.0&&latest[0]<0.5 {score*=0.3;}
  if !score.is_finite(){return false}
  out[i]=score;start=end as usize;
 }
 start==n
}
// SAFETY: JNI validates counts and passes separate fixed-size C arrays.
#[unsafe(no_mangle)]pub unsafe extern "C" fn predict_scores(f:*const f64,n:usize,ends:*const i32,newest:*const i32,g:usize,out:*mut f64)->i32{
 if f.is_null()||ends.is_null()||newest.is_null()||out.is_null()||n>CALL_LIMIT*FIELDS||g>CALL_LIMIT{return 0}
 score_groups(unsafe{core::slice::from_raw_parts(f,n)},unsafe{core::slice::from_raw_parts(ends,g)},unsafe{core::slice::from_raw_parts(newest,g)},unsafe{core::slice::from_raw_parts_mut(out,g)}) as i32
}
#[cfg(test)]mod predictor_tests{use super::*;
#[test]fn known_weights_and_recent_missed(){let f=[0.0,0.0,1.0,0.0,1.0,0.0,0.0,1.0,2.0,0.0];let mut out=[0.;2];assert!(score_groups(&f,&[1,2],&[0,1],&mut out));assert_eq!(out,[0.3,5.2]);}
#[test]fn malformed(){let f=[0.0,0.0,1.0,0.0,1.0];let mut out=[0.];assert!(!score_groups(&f,&[1],&[1],&mut out));assert!(!score_groups(&[f64::NAN,0.,1.,0.,1.],&[1],&[0],&mut out));}
}
