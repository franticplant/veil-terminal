//! SSH: the transport the engine gets from a [`Dialer`], host-key
//! verification against the known-hosts file, and authentication. Everything
//! that needs a human decision goes through [`Prompter`].

use std::future::Future;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::client;
use russh::keys::{HashAlg, PublicKey, PublicKeyOrCertificate};
use russh::{MethodKind, MethodSet};
use veil_protocol::v1;

use crate::session::{Answer, Prompter, Spec};

/// russh's callback object: decides on the server's host key.
pub(crate) struct Client {
    pub prompter: Arc<Prompter>,
    pub host: String,
    pub port: u16,
    /// Trusted host keys (a capability: the Android side in the VM layout).
    pub host_keys: Arc<dyn veil_caps::HostKeyStore>,
    /// Why the key was refused, for the session's closing detail.
    pub refusal: Arc<Mutex<Option<String>>>,
    /// What the key exchange negotiated, once it is done.
    pub negotiated: Arc<Mutex<Option<v1::ConnectionSecurity>>>,
}

/// Ciphers that carry their own authentication (no separate MAC).
fn is_aead(cipher: &str) -> bool {
    cipher.contains("poly1305") || cipher.contains("gcm")
}

/// The MAC protecting one direction, empty for none. AEAD ciphers
/// authenticate themselves; a MAC negotiated alongside one is unused.
fn effective_mac(cipher: &str, mac: &str) -> String {
    if mac == "none" || is_aead(cipher) {
        String::new()
    } else {
        mac.to_string()
    }
}

/// One name for an algorithm negotiated separately for each direction. They
/// nearly always agree; if not, says which is which.
fn both_directions(sent: &str, received: &str) -> String {
    match (sent, received) {
        (s, r) if s == r => s.to_string(),
        (s, "") => format!("{s} (sent)"),
        ("", r) => format!("{r} (received)"),
        (s, r) => format!("{s} (sent), {r} (received)"),
    }
}

/// Key exchanges that are hybrid post-quantum.
pub(crate) fn is_post_quantum(kex: &str) -> bool {
    kex.starts_with("mlkem") || kex.starts_with("sntrup")
}

impl Client {
    fn refuse(&self, why: String) -> Result<bool, russh::Error> {
        self.prompter.log(v1::LogLevel::Warn, "hostkeys", &why);
        *self.refusal.lock().unwrap_or_else(|e| e.into_inner()) = Some(why);
        Ok(false)
    }
}

impl client::Handler for Client {
    type Error = russh::Error;

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let kex = names.kex.as_ref().to_string();
        let sent = names.client_cipher.as_ref();
        let received = names.server_cipher.as_ref();
        let security = v1::ConnectionSecurity {
            post_quantum: is_post_quantum(&kex),
            kex,
            mac: both_directions(
                &effective_mac(sent, names.client_mac.as_ref()),
                &effective_mac(received, names.server_mac.as_ref()),
            ),
            cipher: both_directions(sent, received),
            host_key_algorithm: names.key.to_string(),
        };
        self.prompter.log(
            v1::LogLevel::Info,
            "ssh",
            &format!(
                "key exchange {} ({}), cipher {}, host key {}",
                security.kex,
                if security.post_quantum {
                    "post-quantum hybrid"
                } else {
                    "classical"
                },
                security.cipher,
                security.host_key_algorithm
            ),
        );
        *self.negotiated.lock().unwrap_or_else(|e| e.into_inner()) = Some(security);
        Ok(())
    }

    async fn check_server_key(
        &mut self,
        key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let key: &PublicKey = match key {
            PublicKeyOrCertificate::PublicKey { key, .. } => key,
            PublicKeyOrCertificate::Certificate(_) => {
                return self.refuse(
                    "the server presented a host certificate; those are not supported yet".into(),
                );
            }
        };
        let fingerprint = key.fingerprint(HashAlg::Sha256).to_string();
        match self.host_keys.check(&self.host, self.port, key) {
            Ok(veil_caps::HostKeyCheck::Known) => {
                self.prompter.log(
                    v1::LogLevel::Debug,
                    "hostkeys",
                    &format!("known {} key {fingerprint}", key.algorithm()),
                );
                return Ok(true);
            }
            Ok(veil_caps::HostKeyCheck::Unknown) => {}
            Ok(veil_caps::HostKeyCheck::Changed { detail }) => {
                return self.refuse(format!(
                    "HOST KEY CHANGED: {}:{} now presents {} {fingerprint}, which {detail}. This \
                     can mean an attack. Remove the old key only if you know why it changed.",
                    self.host,
                    self.port,
                    key.algorithm()
                ));
            }
            Err(e) => return self.refuse(e),
        }

        self.prompter
            .state(v1::SessionPhase::VerifyingHost, "")
            .await;
        let answer = self
            .prompter
            .ask(|session_id, prompt_id| {
                v1::engine_msg::Body::HostKeyPrompt(v1::HostKeyPrompt {
                    session_id,
                    prompt_id,
                    host: self.host.clone(),
                    port: self.port as u32,
                    algorithm: key.algorithm().to_string(),
                    fingerprint: fingerprint.clone(),
                    status: v1::HostKeyStatus::Unknown as i32,
                })
            })
            .await;
        match answer {
            Some(Answer::HostKey(v1::HostKeyDecision::AcceptOnce)) => {
                self.prompter.log(
                    v1::LogLevel::Info,
                    "hostkeys",
                    &format!("accepted {fingerprint} once"),
                );
                Ok(true)
            }
            Some(Answer::HostKey(v1::HostKeyDecision::AcceptAndRemember)) => {
                if let Err(e) = self.host_keys.learn(&self.host, self.port, key) {
                    return self.refuse(e);
                }
                self.prompter.log(
                    v1::LogLevel::Info,
                    "hostkeys",
                    &format!("accepted and recorded {fingerprint}"),
                );
                Ok(true)
            }
            Some(_) => self.refuse("host key rejected".into()),
            None => self.refuse("no answer to the host key prompt".into()),
        }
    }
}

/// How many times credentials may be re-asked after a rejection.
const AUTH_ATTEMPTS: u32 = 3;

/// Asks the frontend's signer to sign a userauth request with one of the
/// session's public keys. The private key never reaches the engine.
struct PromptSigner<'a> {
    prompter: &'a Prompter,
    spec: &'a Spec,
}

#[derive(Debug)]
pub(crate) enum SignError {
    Send,
    Refused,
}

impl From<russh::SendError> for SignError {
    fn from(_: russh::SendError) -> Self {
        SignError::Send
    }
}

impl russh::Signer for PromptSigner<'_> {
    type Error = SignError;

    fn auth_sign(
        &mut self,
        key: &russh::keys::agent::AgentIdentity,
        _hash_alg: Option<HashAlg>,
        mut to_sign: Vec<u8>,
    ) -> impl Future<Output = Result<Vec<u8>, SignError>> + Send {
        let public = match key {
            russh::keys::agent::AgentIdentity::PublicKey { key, .. } => key.to_openssh().ok(),
            _ => None,
        };
        async move {
            let public = public.ok_or(SignError::Refused)?;
            let answer = self
                .prompter
                .ask(|session_id, prompt_id| {
                    v1::engine_msg::Body::SignRequest(v1::SignRequest {
                        session_id,
                        prompt_id,
                        public_key: public.clone(),
                        username: self.spec.user.clone(),
                        host: self.spec.host.clone(),
                        port: self.spec.port as u32,
                        data: to_sign.clone(),
                    })
                })
                .await;
            match answer {
                Some(Answer::Sign {
                    signature,
                    cancel: false,
                }) if !signature.is_empty() && signature.len() <= MAX_SIGNATURE_BYTES => {
                    // russh sends the request data followed by the signature
                    // blob as an SSH string.
                    to_sign.extend_from_slice(&(signature.len() as u32).to_be_bytes());
                    to_sign.extend_from_slice(&signature);
                    Ok(to_sign)
                }
                _ => Err(SignError::Refused),
            }
        }
    }
}

/// The largest signature blob accepted from the signer.
const MAX_SIGNATURE_BYTES: usize = 2048;

/// Authenticates as `spec.user`: the session's public keys first (each
/// signature asked of the frontend), then password or keyboard-interactive
/// prompts.
/// Performs one SSH transport handshake and authentication over an already
/// connected stream. Jump hosts call this for each hop; the final call is the
/// terminal session.
pub(crate) async fn connect_stream(
    stream: Box<dyn veil_caps::Connection>,
    spec: &Spec,
    env: &crate::session::Env,
    prompter: &Arc<Prompter>,
) -> Result<(client::Handle<Client>, Option<v1::ConnectionSecurity>), String> {
    let mut preferred = russh::Preferred::DEFAULT.clone();
    if !spec.allow_classical_kex {
        preferred.kex = std::borrow::Cow::Owned(
            preferred
                .kex
                .iter()
                .filter(|k| {
                    let n = k.as_ref();
                    is_post_quantum(n) || n.starts_with("ext-info") || n.starts_with("kex-strict")
                })
                .cloned()
                .collect(),
        );
    }
    let config = Arc::new(client::Config {
        inactivity_timeout: None,
        keepalive_interval: Some(Duration::from_secs(30)),
        keepalive_max: 4,
        nodelay: true,
        preferred,
        ..Default::default()
    });
    let refusal = Arc::new(Mutex::new(None));
    let negotiated = Arc::new(Mutex::new(None));
    let handler = Client {
        negotiated: negotiated.clone(),
        prompter: prompter.clone(),
        host: spec.host.clone(),
        port: spec.port,
        host_keys: env.host_keys.clone(),
        refusal: refusal.clone(),
    };
    let mut handle = match client::connect_stream(config, stream, handler).await {
        Ok(h) => h,
        Err(e) => {
            let refused = refusal.lock().unwrap_or_else(|e| e.into_inner()).take();
            if let Some(why) = refused {
                return Err(why);
            }
            if let russh::Error::NoCommonAlgo {
                kind: russh::AlgorithmKind::Kex,
                theirs,
                ..
            } = &e
                && !spec.allow_classical_kex
            {
                return Err(format!(
                    "the server offers no post-quantum key exchange (it offers: {}); allow \
                     classical key exchange for this host to connect anyway",
                    theirs
                        .iter()
                        .filter(|k| !k.starts_with("ext-info") && !k.starts_with("kex-strict"))
                        .cloned()
                        .collect::<Vec<_>>()
                        .join(", ")
                ));
            }
            return Err(format!("SSH handshake failed: {e}"));
        }
    };
    authenticate(&mut handle, prompter, spec).await?;
    let security = negotiated.lock().unwrap_or_else(|e| e.into_inner()).clone();
    Ok((handle, security))
}

pub(crate) async fn authenticate(
    handle: &mut client::Handle<Client>,
    prompter: &Prompter,
    spec: &Spec,
) -> Result<(), String> {
    let user = spec.user.as_str();
    let err = |e: russh::Error| format!("authentication failed: {e}");
    let first = handle.authenticate_none(user).await.map_err(err)?;
    let mut methods = match first {
        russh::client::AuthResult::Success => return Ok(()),
        russh::client::AuthResult::Failure {
            remaining_methods, ..
        } => remaining_methods,
    };

    if methods.contains(&MethodKind::PublicKey) {
        for key in &spec.keys {
            let mut signer = PromptSigner { prompter, spec };
            match handle
                .authenticate_publickey_with(user, key.clone(), None, &mut signer)
                .await
            {
                Ok(russh::client::AuthResult::Success) => {
                    prompter.log(
                        v1::LogLevel::Info,
                        "ssh",
                        &format!("authenticated with key {}", key.algorithm()),
                    );
                    return Ok(());
                }
                Ok(russh::client::AuthResult::Failure {
                    remaining_methods, ..
                }) => {
                    prompter.log(v1::LogLevel::Info, "ssh", "the server did not accept a key");
                    methods = remaining_methods;
                }
                Err(SignError::Refused) => {
                    prompter.log(v1::LogLevel::Warn, "ssh", "the signer refused to sign");
                }
                Err(SignError::Send) => {
                    return Err("connection lost during key authentication".into());
                }
            }
        }
    }

    for attempt in 0..AUTH_ATTEMPTS {
        let retry = attempt > 0;
        if methods.contains(&MethodKind::Password) {
            let Some(mut responses) = ask_auth(
                prompter,
                user,
                v1::AuthKind::Password,
                "",
                "",
                vec![v1::AuthField {
                    label: "Password".into(),
                    echo: false,
                }],
                retry,
            )
            .await?
            else {
                return Err("authentication cancelled".into());
            };
            let password = responses.pop().unwrap_or_default();
            match handle
                .authenticate_password(user, password)
                .await
                .map_err(err)?
            {
                russh::client::AuthResult::Success => return Ok(()),
                russh::client::AuthResult::Failure {
                    remaining_methods, ..
                } => methods = remaining_methods,
            }
        } else if methods.contains(&MethodKind::KeyboardInteractive) {
            let mut reply = handle
                .authenticate_keyboard_interactive_start(user, None)
                .await
                .map_err(err)?;
            let mut first_round = true;
            loop {
                match reply {
                    client::KeyboardInteractiveAuthResponse::Success => return Ok(()),
                    client::KeyboardInteractiveAuthResponse::Failure {
                        remaining_methods, ..
                    } => {
                        methods = remaining_methods;
                        break;
                    }
                    client::KeyboardInteractiveAuthResponse::InfoRequest {
                        name,
                        instructions,
                        prompts,
                    } => {
                        let responses = if prompts.is_empty() {
                            Vec::new()
                        } else {
                            let fields = prompts
                                .iter()
                                .map(|p| v1::AuthField {
                                    label: p.prompt.clone(),
                                    echo: p.echo,
                                })
                                .collect();
                            match ask_auth(
                                prompter,
                                user,
                                v1::AuthKind::KeyboardInteractive,
                                &name,
                                &instructions,
                                fields,
                                retry && first_round,
                            )
                            .await?
                            {
                                Some(r) if r.len() == prompts.len() => r,
                                Some(_) => return Err("wrong number of answers".into()),
                                None => return Err("authentication cancelled".into()),
                            }
                        };
                        first_round = false;
                        reply = handle
                            .authenticate_keyboard_interactive_respond(responses)
                            .await
                            .map_err(err)?;
                    }
                }
            }
        } else {
            return Err(format!(
                "the server offers no method this client supports (offered: {})",
                describe(&methods)
            ));
        }
    }
    Err(format!(
        "authentication failed after {AUTH_ATTEMPTS} attempts (server offers: {})",
        describe(&methods)
    ))
}

async fn ask_auth(
    prompter: &Prompter,
    user: &str,
    kind: v1::AuthKind,
    name: &str,
    instruction: &str,
    fields: Vec<v1::AuthField>,
    retry: bool,
) -> Result<Option<Vec<String>>, String> {
    let answer = prompter
        .ask(|session_id, prompt_id| {
            v1::engine_msg::Body::AuthPrompt(v1::AuthPrompt {
                session_id,
                prompt_id,
                kind: kind as i32,
                username: user.to_string(),
                name: name.to_string(),
                instruction: instruction.to_string(),
                fields: fields.clone(),
                retry,
            })
        })
        .await;
    match answer {
        Some(Answer::Auth { cancel: true, .. }) | None => Ok(None),
        Some(Answer::Auth { responses, .. }) => Ok(Some(responses)),
        Some(_) => Err("unexpected answer to an authentication prompt".into()),
    }
}

fn describe(methods: &MethodSet) -> String {
    let names: Vec<&str> = methods.iter().map(<&str>::from).collect();
    if names.is_empty() {
        "none".into()
    } else {
        names.join(", ")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// russh gates algorithms behind crate features and leaves out, silently,
    /// whatever is not enabled: a missing feature would drop post-quantum key
    /// exchange or make servers unreachable without a build error.
    #[test]
    fn offers_every_algorithm() {
        let offered = russh::Preferred::DEFAULT;
        let kex: Vec<&str> = offered.kex.iter().map(|n| n.as_ref()).collect();
        for name in [
            "mlkem768x25519-sha256",
            "curve25519-sha256",
            "diffie-hellman-group-exchange-sha256",
            "diffie-hellman-group14-sha256",
            "diffie-hellman-group16-sha512",
        ] {
            assert!(kex.contains(&name), "{name} missing from {kex:?}");
        }
        let ciphers: Vec<&str> = offered.cipher.iter().map(|n| n.as_ref()).collect();
        assert_eq!(
            ciphers,
            [
                "chacha20-poly1305@openssh.com",
                "aes256-gcm@openssh.com",
                "aes256-ctr",
                "aes192-ctr",
                "aes128-ctr",
            ]
        );
        let keys: Vec<String> = offered.key.iter().map(|a| a.to_string()).collect();
        for name in [
            "ssh-ed25519",
            "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384",
            "ecdsa-sha2-nistp521",
            "rsa-sha2-512",
            "rsa-sha2-256",
        ] {
            assert!(
                keys.iter().any(|k| k == name),
                "{name} missing from {keys:?}"
            );
        }
    }

    #[test]
    fn describes_each_direction() {
        assert_eq!(both_directions("aes256-ctr", "aes256-ctr"), "aes256-ctr");
        assert_eq!(both_directions("", ""), "");
        assert_eq!(both_directions("a", "b"), "a (sent), b (received)");
        assert_eq!(both_directions("", "b"), "b (received)");
        assert_eq!(both_directions("a", ""), "a (sent)");
        assert_eq!(
            effective_mac("aes256-ctr", "hmac-sha2-256"),
            "hmac-sha2-256"
        );
        assert_eq!(effective_mac("aes256-gcm@openssh.com", "hmac-sha2-256"), "");
    }
}
