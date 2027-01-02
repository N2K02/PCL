// Native PCL kernels; the secure transport uses the Rust standard library.
const LIMIT:usize=8_000_000;
const MAX_ROWS:usize=100_000;
// ASCII fast path. A Unicode code unit always triggers the existing complete
// Kotlin implementation; offsets are UTF-16, never decoded or retained here.
fn scan_rows(s: &[u16], mut row: impl FnMut(usize, usize, usize)->Option<()>) -> Option<i32> {
    if s.len() > LIMIT { return None; }
    let (mut start, mut split, mut digit, mut count) = (0, None, false, 0);
    for (i, &x) in s.iter().enumerate() {
        if x > 127 { return None; }
        match x {
            10 => {
                if let Some(tab) = split { if digit { count += 1; row(start,tab,i)?; } }
                start = i + 1; split = None; digit = false;
            }
            9 if split.is_none() => split = Some(i),
            48..=57 if split.is_some() => digit = true,
            _ => {}
        }
    }
    if let Some(tab) = split { if digit { count += 1; row(start,tab,s.len())?; } }
    Some(count)
}

fn count_rows(s:&[u16])->Option<i32>{ scan_rows(s,|_,_,_|Some(())) }

fn contact_offsets(s: &[u16], out: &mut [i32]) -> bool {
    if out.len()%3 != 0 || out.len()/3 > MAX_ROWS { return false; }
    let mut i = 0;
    // JNI counted this immutable String before allocating output. Recheck bounds
    // and actual count in the second pass; an invalid result is never returned.
    scan_rows(s, |start, tab, end| {
        let row=out.get_mut(i..i+3)?;
        row.copy_from_slice(&[start as i32,tab as i32,end as i32]);
        i += 3;
        Some(())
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
#[test]fn bounded_offset_visitor_stops_at_first_rejected_row(){
    let data:Vec<u16>="a\t1\nb\t2\nc\t3".encode_utf16().collect();
    let mut visits=0;
    assert_eq!(scan_rows(&data,|_,_,_|{visits+=1;if visits==2{None}else{Some(())}}),None);
    assert_eq!(visits,2);
    assert_eq!(count_rows(&data),Some(3));
    let mut short=[99;3];
    assert!(!contact_offsets(&data,&mut short));
    assert_eq!(short,[0,1,3]);
    assert!(!contact_offsets(&data,&mut []));
    let mut full=[0;9];
    assert!(contact_offsets(&data,&mut full));
    assert_eq!(full,[0,1,3,4,5,7,8,9,11]);
}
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

// App-owned T9/name prefix and number substring search. The JVM retains
// Unicode/Normalizer semantics, text construction and ownership of both
// immutable direct buffers. Native only sees digit/underscore metadata.
const MAX_SEARCH_ROWS:usize=30_000;
const MAX_SEARCH_TEXT:usize=1_000_000;
const MAX_QUERY:usize=256;
const MAX_RESULTS:usize=50;

fn starts_joined(words:&[u16],query:&[u16])->bool{
 let mut n=0;
 for &ch in words {
  if ch==0{continue}
  if ch!=query[n]{return false}
  n+=1;if n==query.len(){return true}
 }
 false
}

fn dial_find(text:&[u16],offsets:&[i32],query:&[u16],out:&mut[i32])->Option<usize>{
 if text.len()>MAX_SEARCH_TEXT || offsets.len()%2!=0 || offsets.is_empty() ||
    offsets.len()/2>MAX_SEARCH_ROWS || !(2..=MAX_QUERY).contains(&query.len()) ||
    out.is_empty() || out.len()>MAX_RESULTS{return None}
 let mut last=0;
 for &end in offsets{
  if end<0 || (end as usize)<last || end as usize>text.len(){return None}
  last=end as usize;
 }
 if last!=text.len(){return None}
 let row=|i:usize| {
  let start=if i==0{0}else{offsets[2*i-1] as usize};
  let split=offsets[2*i] as usize;let end=offsets[2*i+1] as usize;
  (&text[start..split],&text[split..end])
 };
 let mut n=0;
 // Name/T9 results precede number substring matches; deduplicate by exact
 // canonical digits, including an empty digit sequence, just like distinctBy.
 for by_name in [true,false]{
  for i in 0..offsets.len()/2{
   let (words,digits)=row(i);
   let matches=if by_name {words.split(|&x|x==0).any(|word|word.starts_with(query))||starts_joined(words,query)}
               else {digits.windows(query.len()).any(|part|part==query)};
   if matches && !out[..n].iter().any(|&old|row(old as usize).1==digits){
    out[n]=i as i32;n+=1;
    if n==out.len(){return Some(n)}
   }
  }
 }
 Some(n)
}

// SAFETY: JNI obtains typed direct buffer capacities and addresses, releases
// query before return; Kotlin holds both immutable buffers for this call only.
#[unsafe(no_mangle)]pub unsafe extern "C" fn dial_search(text:*const u16,n:usize,offsets:*const i32,o:usize,
 query:*const u16,q:usize,out:*mut i32,r:usize)->i32{
 if text.is_null()||offsets.is_null()||query.is_null()||out.is_null()||
  n>MAX_SEARCH_TEXT||o>MAX_SEARCH_ROWS*2||q>MAX_QUERY||r>MAX_RESULTS||
  (text as usize)%2!=0||(offsets as usize)%4!=0||(query as usize)%2!=0||(out as usize)%4!=0{return -1}
 dial_find(unsafe{core::slice::from_raw_parts(text,n)},unsafe{core::slice::from_raw_parts(offsets,o)},
  unsafe{core::slice::from_raw_parts(query,q)},unsafe{core::slice::from_raw_parts_mut(out,r)}).map_or(-1,|v|v as i32)
}

#[cfg(test)]mod dial_tests{
 use super::*;
 fn fixture(rows:&[(&str,&str)]) -> (Vec<u16>,Vec<i32>){
  let mut text=Vec::new();let mut ends=Vec::new();
  for (name,digits) in rows{ text.extend(name.encode_utf16());ends.push(text.len() as i32);
   text.extend(digits.encode_utf16());ends.push(text.len() as i32); }
  (text,ends)
 }
 #[test]fn names_before_digits_and_deduplicate(){
  let (text,ends)=fixture(&[("111","5620"),("56\x002","123"),("562","123"),("562","456"),("x\x00562","")]);
  let q:Vec<_>="562".encode_utf16().collect();let mut out=[-1;5];
  assert_eq!(dial_find(&text,&ends,&q,&mut out),Some(4));
  assert_eq!(&out[..4],&[1,3,4,0]);
  assert_eq!(dial_find(&text,&ends,&q,&mut out[..2]),Some(2));
  assert_eq!(&out[..2],&[1,3]);
 }
 #[test]fn malformed_offsets_and_limits(){
  let (text,mut ends)=fixture(&[("56","12")]);let q:Vec<_>="56".encode_utf16().collect();let mut out=[99;2];
  ends[0]=i32::MAX;assert_eq!(dial_find(&text,&ends,&q,&mut out),None);assert_eq!(out,[99;2]);
  assert_eq!(dial_find(&text,&[2,4],&q,&mut []),None);
  assert_eq!(dial_find(&text,&[2,-1],&q,&mut out),None);
  assert_eq!(dial_find(&text,&[2,3],&q,&mut out),None);
 }
}


// Outbound snapshot serializer. Only ASCII is accepted so Kotlin's complete
// Unicode-aware cleanup stays the fallback. Preserve interior whitespace and
// the exact Kotlin trim/replace behavior, row and chunk order.
fn trim_space(x:u16)->bool{matches!(x,9..=13|28..=32)}
fn clean_char(x:u16)->u16{if matches!(x,9|10|13|124){32}else{x}}
fn serialize_contacts(raw:&[u16],ends:&[i32],out:&mut[u16],chunk_ends:&mut[i32],max_chars:usize)->Option<usize>{
 if ends.is_empty()||ends.len()%2!=0||ends.len()/2>30_000||raw.len()>LIMIT||out.len()>LIMIT||
     out.len()!=raw.len()+ends.len()||chunk_ends.len()!=ends.len()/2||!(1..=12_000).contains(&max_chars){return None}
 let mut prev=0;
 for &end in ends{
   if end<0||(end as usize)<prev||(end as usize)>raw.len()||(end as usize)-prev>65_536{return None}
   prev=end as usize;
 }
 if prev!=raw.len()||raw.iter().any(|&x|x>127){return None}
 let mut at=0;let mut input_at=0;let mut chunk_start=0;let mut chunks=0;
 for row in ends.chunks_exact(2){
   let start=at;
   for (i,&end) in row.iter().enumerate(){
      let field=&raw[input_at..end as usize];input_at=end as usize;
      let first=field.iter().position(|&x|!trim_space(clean_char(x))).unwrap_or(field.len());
      let last=field.iter().rposition(|&x|!trim_space(clean_char(x))).map_or(first,|x|x+1);
      for &x in &field[first..last]{out[at]=clean_char(x);at+=1;}
      out[at]=if i==0{9}else{10};at+=1;
   }
   let row_len=at-start;
   if row_len>65_536-"CONTACTS|".len(){return None}
   if start>chunk_start && at-chunk_start>max_chars{
      chunk_ends[chunks]=start as i32;chunks+=1;chunk_start=start;
   }
   if row_len>max_chars{
      chunk_ends[chunks]=at as i32;chunks+=1;chunk_start=at;
   }
 }
 if at>chunk_start{chunk_ends[chunks]=at as i32;chunks+=1;}
 Some(chunks)
}

// SAFETY: JNI verifies all array lengths, and owns the separately typed,
// non-overlapping input/output arrays for this synchronous call only.
#[unsafe(no_mangle)]pub unsafe extern "C" fn chunk_contacts(raw:*const u16,n:usize,ends:*const i32,e:usize,
 out:*mut u16,o:usize,chunks:*mut i32,c:usize,max:usize)->i32{
 if raw.is_null()||ends.is_null()||out.is_null()||chunks.is_null()||n>LIMIT||e>60_000||o>LIMIT||c>30_000{return -1}
 serialize_contacts(unsafe{core::slice::from_raw_parts(raw,n)},unsafe{core::slice::from_raw_parts(ends,e)},
     unsafe{core::slice::from_raw_parts_mut(out,o)},unsafe{core::slice::from_raw_parts_mut(chunks,c)},max)
     .map_or(-1,|v|v as i32)
}

#[cfg(test)]mod outbound_tests{
 use super::*;
 #[test]fn chunks_and_trim(){
  let raw:Vec<u16>=" A|b	 +123  	 xyz
5".encode_utf16().collect();
  let ends=[6,12,18,19];let mut out=vec![0;raw.len()+ends.len()];let mut chunks=[0;2];
  // Also reject offsets outside the input and invalid ordering.
  assert!(serialize_contacts(&raw,&[6,12,18,99],&mut out,&mut chunks,10).is_none());
  let a:Vec<u16>=" A|b	".encode_utf16().collect();let b:Vec<u16>=" +123  ".encode_utf16().collect();
  let c:Vec<u16>="	 xyz
".encode_utf16().collect();let d:Vec<u16>="5".encode_utf16().collect();
  let raw=[a.clone(),b.clone(),c.clone(),d.clone()].concat();
  let ends=[a.len() as i32,(a.len()+b.len()) as i32,(a.len()+b.len()+c.len()) as i32,raw.len() as i32];
  let mut out=vec![0;raw.len()+ends.len()];
  assert_eq!(serialize_contacts(&raw,&ends,&mut out,&mut chunks,10),Some(2));
  assert_eq!(String::from_utf16(&out[..chunks[1] as usize]).unwrap(),"A b	+123
xyz	5
");
  assert_eq!(chunks,[9,15]);
 }
 #[test]fn rejects_unicode_and_bad_shapes(){
  let raw:Vec<u16>="é12".encode_utf16().collect();let mut out=[99;5];let mut ends=[0];
  assert!(serialize_contacts(&raw,&[1,3],&mut out,&mut ends,12).is_none());assert_eq!(out,[99;5]);
  assert!(serialize_contacts(&raw,&[3,1],&mut out,&mut ends,12).is_none());
 }
}

// Contact transfer lifecycle: only length/presence flags cross JNI. Socket
// lease, offered/received hash, actual buffer and SHA-256 verification remain
// Kotlin-owned, so this cannot grant permissions or persist unverified data.
const RECEIVE_MASK:i64=(1<<27)-1;
const REJECT:i64=1<<32;
fn receive_step(state:i64,op:i32,arg:i64)->i64{
 if state<0||state&!RECEIVE_MASK!=0{return -1}
 let flags=state&7;let len=state>>3;
 if len>LIMIT as i64||(flags&4==0&&len!=0){return -1}
 match op{
  0 if arg==0||arg==1=>(state&!1)|arg, // new offer
  1=>(flags&1)|((flags&1)<<1)|4, // begin reset and bind offer
  2 if arg>=0=>{
    if flags&4==0{return state}
    if arg>LIMIT as i64-len {(flags&3)|REJECT}
    else {flags|((len+arg)<<3)}
  }
  3=>flags&1, // end, preserve most recent offer
  4=>0,
  _=>-1,
 }
}
#[unsafe(no_mangle)]pub extern "C" fn receive_state(state:i64,op:i32,arg:i64)->i64{receive_step(state,op,arg)}

// The only accepted hash format is 64 hex characters, not a replacement
// for cryptographic verification or authenticated Bluetooth authority.
fn hash_format(input:&[u16])->bool{input.len()==64&&input.iter().all(|&x|matches!(x,48..=57|65..=70|97..=102))}
#[unsafe(no_mangle)]pub unsafe extern "C" fn contact_hash_format(input:*const u16,len:usize)->i32{
 if input.is_null()||len!=64{return 0}
 hash_format(unsafe{core::slice::from_raw_parts(input,len)}) as i32
}

// Remote ring local deadline. Caller has already authenticated/correlated
// the current Bluetooth session; never acts on a Gateway call.
const NATIVE_INVALID:i64=i64::MIN;
fn ring_step(op:i32,confirmed:i64,max:i64,now:i64,refresh:bool,response:i64,pending:i64)->i64{
 if confirmed<0||max<0||now<0||confirmed>max{return NATIVE_INVALID}
 match op{
  0|1=>{
   if !refresh||now>=confirmed||op==1&&(response<=0||response!=pending){return -1}
   now.checked_add(3000).map_or(NATIVE_INVALID,|v|v.min(max))
  }
  2=>(now>=confirmed) as i64,
  3=>confirmed.saturating_sub(now).clamp(0,1000),
  _=>NATIVE_INVALID,
 }
}
#[unsafe(no_mangle)]pub extern "C" fn ring_state(op:i32,confirmed:i64,max:i64,now:i64,refresh:i32,response:i64,pending:i64)->i64{
 if !(0..=1).contains(&refresh){return NATIVE_INVALID}
 ring_step(op,confirmed,max,now,refresh!=0,response,pending)
}

// Reconnection suppression state: old in-flight calls remain invalid until
// confirmed IDLE. No call command or phone state is synthesized.
#[unsafe(no_mangle)]pub extern "C" fn recovery_state(awaiting:i32,idle:i32)->i32{
 if !(0..=1).contains(&awaiting)||!(0..=1).contains(&idle){return -1}
 if awaiting==0{1}else if idle==1{0}else{2}
}

#[cfg(test)]mod session_tests{
 use super::*;
 #[test]fn contact_session_binding_and_overflow(){
  let mut s=receive_step(0,0,1);s=receive_step(s,1,0);assert_eq!(s,7);
  s=receive_step(s,0,0);assert_eq!(s,6); // offered invalid, receiving remains bound
  s=receive_step(s,2,LIMIT as i64);assert_eq!(s>>3,LIMIT as i64);
  assert_eq!(receive_step(s,2,1),2|REJECT);
  assert_eq!(receive_step(2,2,30),2);
  assert_eq!(receive_step(2,3,0),0);
  assert_eq!(receive_step(7,3,0),1);
  assert_eq!(receive_step(7,4,0),0);
  assert_eq!(receive_step(-1,2,1),-1);
  assert_eq!(receive_step(0,2,-1),-1);
  assert!(hash_format(&[65;64]));assert!(!hash_format(&[71;64]));
 }
 #[test]fn ring_deadline_and_generation(){
  assert_eq!(ring_step(1,3000,90000,1000,true,2,1),-1);
  assert_eq!(ring_step(1,3000,90000,1000,true,1,1),4000);
  assert_eq!(ring_step(0,3000,90000,0,false,0,0),-1);
  assert_eq!(ring_step(0,3000,90000,3000,true,0,0),-1);
  assert_eq!(ring_step(1,90000,90000,89000,true,1,1),90000);
  assert_eq!(ring_step(2,90000,90000,90000,true,0,0),1);
  assert_eq!(ring_step(3,3000,90000,2900,true,0,0),100);
  assert_eq!(ring_step(0,i64::MAX,i64::MAX,i64::MAX-1,true,0,0),NATIVE_INVALID);
  assert_eq!((recovery_state(0,0),recovery_state(1,0),recovery_state(1,1)),(1,2,0));
 }
}

mod call_policy;

mod link_policy;

mod secure_jni;

mod voice_jni;

mod advanced_policy;

mod live_voice;
