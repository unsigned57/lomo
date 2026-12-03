use std::fs::File;

use lomo_core::LomoError;

#[cfg(any(target_os = "android", target_os = "linux"))]
mod platform {
    use std::{
        io::IoSliceMut,
        mem::MaybeUninit,
        os::unix::net::{SocketAddr, UnixListener},
        sync::Mutex,
    };

    #[cfg(target_os = "android")]
    use std::os::android::net::SocketAddrExt;
    #[cfg(target_os = "linux")]
    use std::os::linux::net::SocketAddrExt;

    use crate::exchange::generate_random_nonce;
    use rustix::net::{
        RecvAncillaryBuffer, RecvAncillaryMessage, RecvFlags, ReturnFlags, recvmsg, sockopt,
    };

    use crate::error::{permission, storage, validation};

    use super::{File, LomoError};

    /// A one-shot abstract Unix socket for a file handle sent by the current process.
    #[derive(Debug)]
    pub struct DescriptorReceiver {
        name: String,
        listener: Mutex<Option<UnixListener>>,
    }

    impl DescriptorReceiver {
        /// Opens a nonblocking local endpoint with an unguessable name.
        ///
        /// # Errors
        /// Returns platform failures if the endpoint cannot be reserved.
        pub fn open() -> Result<Self, LomoError> {
            let name = format!("lomo-fd-{}", generate_random_nonce()?);
            let address = SocketAddr::from_abstract_name(&name)
                .map_err(|error| storage("descriptor_socket_address", &error.to_string()))?;
            let listener = UnixListener::bind_addr(&address)
                .map_err(|error| storage("descriptor_socket_bind", &error.to_string()))?;
            listener
                .set_nonblocking(true)
                .map_err(|error| storage("descriptor_socket_mode", &error.to_string()))?;
            Ok(Self {
                name,
                listener: Mutex::new(Some(listener)),
            })
        }

        /// Name to pass to the platform's abstract socket API.
        #[must_use]
        pub fn name(&self) -> &str {
            &self.name
        }

        /// Takes ownership of the single file descriptor already sent by the current process.
        ///
        /// # Errors
        /// Rejects repeated use, wrong peers, incomplete messages, and invalid descriptor counts.
        pub fn receive(&self) -> Result<File, LomoError> {
            let listener = self
                .listener
                .lock()
                .map_err(|error| storage("descriptor_socket_lock", &error.to_string()))?
                .take()
                .ok_or_else(|| {
                    validation(
                        "descriptor_already_consumed",
                        "the receiver has already been used",
                    )
                })?;
            let (peer, _) = listener
                .accept()
                .map_err(|error| storage("descriptor_socket_accept", &error.to_string()))?;
            let credentials = sockopt::socket_peercred(&peer)
                .map_err(|error| storage("descriptor_socket_peer", &error.to_string()))?;
            if credentials.pid.as_raw_nonzero().get().cast_unsigned() != std::process::id() {
                return Err(permission(
                    "descriptor_socket_peer",
                    "the sending process is not the current process",
                ));
            }
            let mut control = [MaybeUninit::uninit(); rustix::cmsg_space!(ScmRights(1))];
            let mut ancillary = RecvAncillaryBuffer::new(&mut control);
            let mut marker = [0];
            let message = recvmsg(
                &peer,
                &mut [IoSliceMut::new(&mut marker)],
                &mut ancillary,
                RecvFlags::CMSG_CLOEXEC | RecvFlags::DONTWAIT,
            )
            .map_err(|error| storage("descriptor_socket_receive", &error.to_string()))?;
            if message.bytes != 1 || message.flags.contains(ReturnFlags::CTRUNC) || marker != [1] {
                return Err(validation(
                    "descriptor_message_invalid",
                    "expected one complete descriptor message",
                ));
            }
            let mut received = ancillary
                .drain()
                .filter_map(|message| {
                    if let RecvAncillaryMessage::ScmRights(descriptors) = message {
                        Some(descriptors)
                    } else {
                        None
                    }
                })
                .flatten();
            match (received.next(), received.next()) {
                (Some(file), None) => Ok(File::from(file)),
                _ => Err(validation(
                    "descriptor_count_invalid",
                    "expected exactly one file descriptor",
                )),
            }
        }
    }
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
mod platform {
    use super::{File, LomoError};

    /// This handle transfer is available on platforms with Linux abstract Unix sockets.
    #[derive(Debug)]
    pub enum DescriptorReceiver {}

    impl DescriptorReceiver {
        /// # Errors
        /// Returns a typed unsupported capability on this platform.
        pub fn open() -> Result<Self, LomoError> {
            Err(crate::error::validation(
                "descriptor_transfer_unavailable",
                "abstract socket handle transfer requires Android or Linux",
            ))
        }

        #[must_use]
        pub fn name(&self) -> &str {
            match *self {}
        }

        /// # Errors
        /// Instances can only be constructed on supported platforms.
        pub fn receive(&self) -> Result<File, LomoError> {
            match *self {}
        }
    }
}

pub use platform::DescriptorReceiver;
