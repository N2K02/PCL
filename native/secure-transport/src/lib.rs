//! PCL's extra authentication/encryption layer above secure RFCOMM.
//! This is a standard Noise NNpsk0 session, not a custom cipher or handshake.
//! An out-of-band high-entropy 32-byte secret must be unique to the paired phones.
//! Never use a human-selected password here. Socket ownership and trusted
//! pairing/storage remain Android responsibilities.
use snow::{Builder, HandshakeState, TransportState};
use zeroize::Zeroize;

pub const HANDSHAKE_BYTES: usize = 48;
pub const MAX_RECORD: usize = 65_535;
pub const MAX_PLAINTEXT: usize = MAX_RECORD - 16;
const PROLOGUE: &[u8] = b"PCL/RFCOMM/secure-link/v1";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure { Invalid, Authentication, State }

pub struct Session {
    handshake: Option<HandshakeState>,
    transport: Option<TransportState>,
}

impl Session {
    pub fn new(initiator: bool, mut secret: [u8; 32]) -> Result<Self, Failure> {
        let result = (|| {
            // Reject a trivially invalid placeholder; generation must use the OS CSPRNG.
            if secret.iter().all(|&b| b == 0) { return Err(Failure::Invalid); }
            let params = "Noise_NNpsk0_25519_ChaChaPoly_BLAKE2s".parse()
                .map_err(|_| Failure::Invalid)?;
            let builder = Builder::new(params).prologue(PROLOGUE)
                .and_then(|b| b.psk(0, &secret)).map_err(|_| Failure::Invalid)?;
            let handshake = if initiator { builder.build_initiator() }
                else { builder.build_responder() }.map_err(|_| Failure::Invalid)?;
            Ok(Self { handshake: Some(handshake), transport: None })
        })();
        secret.zeroize();
        result
    }

    pub fn ready(&self) -> bool { self.transport.is_some() }

    fn fail<T>(&mut self, why: Failure) -> Result<T, Failure> {
        // A corrupt, out-of-order or unauthenticated record is terminal.
        // No nonce retries or plaintext fallback on this session.
        self.handshake = None;
        self.transport = None;
        Err(why)
    }

    fn finish_if_ready(&mut self) -> Result<(), Failure> {
        if self.handshake.as_ref().is_some_and(|h| h.is_handshake_finished()) {
            let handshake = self.handshake.take().ok_or(Failure::State)?;
            match handshake.into_transport_mode() {
                Ok(transport) => self.transport = Some(transport),
                Err(_) => return self.fail(Failure::State),
            }
        }
        Ok(())
    }

    pub fn write_handshake(&mut self, out: &mut [u8; HANDSHAKE_BYTES]) -> Result<(), Failure> {
        let n = match self.handshake.as_mut() {
            Some(h) if h.is_my_turn() => h.write_message(&[], out),
            _ => return self.fail(Failure::State),
        };
        if !matches!(n, Ok(HANDSHAKE_BYTES)) { return self.fail(Failure::Authentication); }
        self.finish_if_ready()
    }

    pub fn read_handshake(&mut self, message: &[u8]) -> Result<(), Failure> {
        if message.len() != HANDSHAKE_BYTES { return self.fail(Failure::Invalid); }
        let mut payload = [0u8; HANDSHAKE_BYTES];
        let n = match self.handshake.as_mut() {
            Some(h) if !h.is_my_turn() => h.read_message(message, &mut payload),
            _ => return self.fail(Failure::State),
        };
        let valid = matches!(n, Ok(0));
        payload.zeroize();
        if !valid { return self.fail(Failure::Authentication); }
        self.finish_if_ready()
    }

    pub fn seal(&mut self, plain: &[u8], out: &mut [u8]) -> Result<usize, Failure> {
        if plain.is_empty() || plain.len() > MAX_PLAINTEXT || out.len() < plain.len() + 16 {
            return self.fail(Failure::Invalid);
        }
        match self.transport.as_mut().map(|t| t.write_message(plain, out)) {
            Some(Ok(n)) if n == plain.len() + 16 => Ok(n),
            _ => self.fail(Failure::Authentication),
        }
    }

    pub fn open(&mut self, cipher: &[u8], out: &mut [u8]) -> Result<usize, Failure> {
        if !(17..=MAX_RECORD).contains(&cipher.len()) || out.len() < cipher.len() - 16 {
            return self.fail(Failure::Invalid);
        }
        match self.transport.as_mut().map(|t| t.read_message(cipher, out)) {
            Some(Ok(n)) if n == cipher.len() - 16 => Ok(n),
            _ => { out.zeroize(); self.fail(Failure::Authentication) }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn pair(secret: [u8; 32]) -> (Session, Session) {
        let mut a = Session::new(true, secret).unwrap();
        let mut b = Session::new(false, secret).unwrap();
        let mut msg = [0; HANDSHAKE_BYTES];
        a.write_handshake(&mut msg).unwrap();
        b.read_handshake(&msg).unwrap();
        assert!(!a.ready() && !b.ready());
        b.write_handshake(&mut msg).unwrap();
        a.read_handshake(&msg).unwrap();
        assert!(a.ready() && b.ready());
        (a, b)
    }
    fn seal(s: &mut Session, p: &[u8]) -> Vec<u8> {
        let mut c = vec![0; p.len() + 16];
        assert_eq!(s.seal(p, &mut c), Ok(c.len())); c
    }
    #[test] fn both_directions_and_frame_boundaries() {
        let (mut a, mut b) = pair([7; 32]);
        for p in [vec![1], b"HELLO|REMOTE|12".to_vec(), vec![0x5a; MAX_PLAINTEXT]] {
            let c = seal(&mut a, &p);
            let mut out = vec![0; p.len()];
            assert_eq!(b.open(&c, &mut out), Ok(p.len()));
            assert_eq!(out, p);
            let c = seal(&mut b, &p);
            assert_eq!(a.open(&c, &mut out), Ok(p.len()));
            assert_eq!(out, p);
        }
    }
    #[test] fn replay_and_tamper_are_terminal() {
        let (mut a, mut b) = pair([3; 32]);
        let p = b"ANSWER|42|9";
        let c = seal(&mut a, p);
        let mut out = [0; 11];
        assert_eq!(b.open(&c, &mut out), Ok(p.len()));
        assert!(b.open(&c, &mut out).is_err());
        assert!(!b.ready());
        let (mut a, mut b) = pair([3; 32]);
        let mut c = seal(&mut a, p);
        c[0] ^= 1;
        assert!(b.open(&c, &mut out).is_err());
        assert!(out.iter().all(|&v| v == 0));
        assert!(!b.ready());
    }
    #[test] fn wrong_key_truncated_and_plaintext_fail_closed() {
        let mut a = Session::new(true, [1; 32]).unwrap();
        let mut b = Session::new(false, [2; 32]).unwrap();
        let mut msg = [0; HANDSHAKE_BYTES];
        a.write_handshake(&mut msg).unwrap();
        assert!(b.read_handshake(&msg).is_err());
        assert!(b.read_handshake(&msg).is_err());
        let mut b = Session::new(false, [1; 32]).unwrap();
        assert!(b.read_handshake(&msg[..47]).is_err());
        let (_, mut b) = pair([5; 32]);
        let mut out = [0; 64];
        assert!(b.open(b"HELLO|GATEWAY|12", &mut out).is_err());
        assert!(!b.ready());
        assert!(Session::new(true, [0; 32]).is_err());
    }
    #[test] fn fresh_session_and_ordering() {
        let (mut a, _) = pair([9; 32]);
        let c = seal(&mut a, b"same");
        let (mut a2, mut b2) = pair([9; 32]);
        let c2 = seal(&mut a2, b"same");
        assert_ne!(c, c2);
        let mut out = [0; 4];
        assert!(b2.open(&c, &mut out).is_err());
        let (mut a, mut b) = pair([9; 32]);
        let _ = seal(&mut a, b"one");
        let second = seal(&mut a, b"two");
        assert!(b.open(&second, &mut out).is_err());
    }
    #[test] fn rejects_prehandshake_and_oversize() {
        let mut a = Session::new(true, [8; 32]).unwrap();
        assert!(a.seal(b"not ready", &mut [0; 32]).is_err());
        let (mut a, _) = pair([8; 32]);
        assert!(a.seal(&vec![1; MAX_PLAINTEXT + 1], &mut vec![0; MAX_RECORD + 1]).is_err());
        assert!(!a.ready());
    }
}
