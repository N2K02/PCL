#![cfg_attr(not(test), no_std)]
// No runtime, allocator, or third-party dependencies are needed by this bounded kernel.
#[cfg(not(test))]
unsafe extern "C" { fn abort() -> !; }
#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! { unsafe { abort() } }

const LIMIT:usize=8_000_000;
// ASCII fast path; any non-ASCII code unit triggers the existing full Unicode Kotlin implementation.
fn count_rows(s:&[u16])->Option<i32>{
 if s.len()>LIMIT{return None} let mut split=false;let mut digit=false;let mut count=0;
 for &x in s {
   if x>127{return None}
   match x {
    10=>{if digit {count+=1} split=false;digit=false;}
    9=>split=true,
    48..=57 if split=>digit=true,
    _=>{}
   }
 }
 if digit {count+=1} Some(count)
}
// SAFETY: verified JNI UTF-16 array length, read-only for callback lifetime.
#[unsafe(no_mangle)] pub unsafe extern "C" fn contact_count(p:*const u16,n:usize)->i32{
 if n>LIMIT || p.is_null(){return -1}
 count_rows(unsafe{core::slice::from_raw_parts(p,n)}).unwrap_or(-1)
}
#[cfg(test)]mod tests{use super::*;fn c(s:&str)->Option<i32>{count_rows(&s.encode_utf16().collect::<Vec<_>>())}
#[test]fn rows(){assert_eq!(c("a\t1\nno\n9\tfoo\nx\t\t5"),Some(2));assert_eq!(c("123\nabc\t\n"),Some(0));assert_eq!(c("\t9\n\n\t0\n"),Some(2));assert_eq!(c(""),Some(0));}
#[test]fn rejected(){assert_eq!(c("N\t١"),None);assert_eq!(c("é\t123"),None);assert_eq!(unsafe{contact_count(std::ptr::null(),1)},-1);}
}
