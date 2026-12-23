#[cfg(test)]
#[cfg(target_os = "linux")]
#[expect(
    clippy::expect_used,
    reason = "the descriptor transfer fixture must succeed"
)]
mod tests {
    use std::{
        io::{IoSlice, Read, Write},
        mem::MaybeUninit,
        os::{
            fd::AsFd,
            linux::net::SocketAddrExt,
            unix::net::{SocketAddr, UnixStream},
        },
    };

    use lomo_platform_fs::DescriptorReceiver;
    use rustix::net::{SendAncillaryBuffer, SendAncillaryMessage, SendFlags, sendmsg};

    #[test]
    fn grants_access_to_an_unlinked_original_and_consumes_the_receiver() {
        let mut temp = tempfile::NamedTempFile::new().expect("original");
        temp.write_all(b"original bytes").expect("write original");
        let fd = temp.reopen().expect("open for host");
        drop(temp);

        let receiver = DescriptorReceiver::open().expect("receiver");
        let address = SocketAddr::from_abstract_name(receiver.name()).expect("address");
        let sender = UnixStream::connect_addr(&address).expect("connect");
        let mut space = [MaybeUninit::uninit(); rustix::cmsg_space!(ScmRights(1))];
        let mut control = SendAncillaryBuffer::new(&mut space);
        let descriptors = [fd.as_fd()];
        assert!(control.push(SendAncillaryMessage::ScmRights(&descriptors)));
        let bytes = sendmsg(
            &sender,
            &[IoSlice::new(&[1])],
            &mut control,
            SendFlags::empty(),
        )
        .expect("send descriptor");
        assert_eq!(bytes, 1);
        drop(fd);
        drop(sender);

        let mut owned = receiver.receive().expect("receive owned descriptor");
        let mut observed = [0; b"original bytes".len()];
        owned
            .read_exact(&mut observed)
            .expect("read granted handle");
        assert_eq!(&observed, b"original bytes");
        let error = receiver.receive().expect_err("receiver is one-shot");
        assert_eq!(error.code(), "descriptor_already_consumed");
    }
}
