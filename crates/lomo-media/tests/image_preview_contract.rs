#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "fixture setup and decoding must succeed"
)]
mod tests {
    use std::io::Cursor;

    use image::{ExtendedColorType, ImageFormat, codecs::jpeg::JpegEncoder};

    #[test]
    fn a_rotated_original_produces_two_oriented_webp_tiers_and_a_content_hash() {
        let mut jpeg = Vec::new();
        let pixels = vec![135; 1200 * 600 * 3];
        JpegEncoder::new(&mut jpeg)
            .encode(&pixels, 1200, 600, ExtendedColorType::Rgb8)
            .expect("encode JPEG");
        let exif = [
            0xff, 0xe1, 0, 34, b'E', b'x', b'i', b'f', 0, 0, b'I', b'I', 42, 0, 8, 0, 0, 0, 1, 0,
            0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0,
        ];
        jpeg.splice(2..2, exif);

        let result = lomo_media::derive_image(Cursor::new(&jpeg)).expect("derive previews");
        assert_eq!(
            (
                result.metadata.width,
                result.metadata.height,
                result.metadata.orientation
            ),
            (600, 1200, 6)
        );
        assert_eq!(
            result.metadata.content_blake3,
            blake3::hash(&jpeg).to_hex().as_str()
        );
        assert_ne!(result.metadata.thumbhash, Vec::<u8>::new());
        for (bytes, expected) in [
            (result.grid_webp, (160, 320)),
            (result.preview_webp, (512, 1024)),
        ] {
            let image = image::load_from_memory_with_format(&bytes, ImageFormat::WebP)
                .expect("decode WebP");
            assert_eq!((image.width(), image.height()), expected);
        }
    }

    #[test]
    fn unrecognized_original_fails_without_creating_derivatives() {
        let error = lomo_media::derive_image(Cursor::new(b"this is not an image"))
            .expect_err("reject non-image");
        assert_eq!(error.code(), "image_preview_decode");
    }
}
