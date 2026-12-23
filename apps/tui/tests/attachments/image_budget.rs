#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "Adversarial fixtures must be constructed successfully before probing"
)]
mod tests {
    use crate::support::{model_with_memos, picker_with_font_size};
    use lomo_core::RelativeWorkspacePath;
    use lomo_tui::{
        effects::{Effect, RuntimeMessage},
        graphics::{self, GraphicsVerdict, ImageState, READY_IMAGE_BUDGET_BYTES, SharedPicker},
        messages::apply_message,
        model::{AppModel, CancelToken, TextAnchor, View},
    };
    use ratatui_image::picker::ProtocolType;
    use std::sync::Arc;

    fn reader_model(paths: &[&str], font: (u16, u16)) -> AppModel {
        let mut model = model_with_memos(1, 80, 96).expect("fixture");
        let mut memo = model.selected_memo().expect("memo").clone();
        memo.attachments = paths
            .iter()
            .map(|path| RelativeWorkspacePath::parse(path).expect("attachment path"))
            .collect();
        model.view = View::Reader {
            memo,
            anchor: TextAnchor::default(),
        };
        let mut picker = picker_with_font_size(font);
        picker.set_protocol_type(ProtocolType::Halfblocks);
        model.graphics = GraphicsVerdict::Ready(SharedPicker::new(picker));
        model
    }

    fn render(effect: Effect, color: u8) -> RuntimeMessage {
        let Effect::LoadImage { req, request } = effect else {
            panic!("the reader must request its visible image");
        };
        let png =
            lomo_tui::media::rgba_to_png(4, 4, &[color, 80, 20, 255].repeat(16)).expect("png");
        let result = graphics::prepare_image(
            &png,
            request.columns,
            request.rows,
            &request.picker,
            &CancelToken::live(),
        )
        .map(Arc::new)
        .map_err(|error| error.to_string());
        RuntimeMessage::Image {
            req,
            request,
            result,
        }
    }

    #[test]
    fn three_large_images_evict_only_the_oldest_and_the_reader_stops_loading() {
        let mut reader = reader_model(&["media/a.png", "media/b.png", "media/c.png"], (33, 66));
        let mut next = graphics::hydrate_images(&mut reader);
        for color in [10, 20, 30] {
            let reply = render(next.expect("each attachment is loaded"), color);
            next = apply_message(&mut reader, reply);
            if color == 20 {
                assert_eq!(
                    reader
                        .images
                        .iter()
                        .filter(|entry| matches!(entry.state, ImageState::Ready(_)))
                        .count(),
                    2
                );
            }
        }
        let [first, second, third] = reader.images.as_slice() else {
            panic!("three distinct images");
        };
        assert!(matches!(first.state, ImageState::Evicted));
        let (ImageState::Ready(b), ImageState::Ready(c)) = (&second.state, &third.state) else {
            panic!("the two most recent images must remain available");
        };
        assert!(b.bytes() + c.bytes() <= READY_IMAGE_BUDGET_BYTES);
        assert!(next.is_none());
        assert!(
            graphics::hydrate_images(&mut reader).is_none(),
            "a settled reader must not reload evicted images"
        );
    }

    #[test]
    fn a_late_reply_cannot_replace_the_new_request_or_hide_a_size_error() {
        let mut reader = reader_model(&["media/a.png"], (56, 112));
        reader.width = 12;
        let old = graphics::hydrate_images(&mut reader).expect("narrow request");
        let late = render(old, 50);
        lomo_tui::update::apply_resize(&mut reader, 80, 96);
        let large = graphics::hydrate_images(&mut reader).expect("wide request");
        assert!(
            graphics::hydrate_images(&mut reader).is_none(),
            "an in-flight attachment is not requested twice"
        );
        assert!(apply_message(&mut reader, late).is_none());
        let current = reader.images.first().expect("attachment");
        assert!(matches!(current.state, ImageState::Loading(_)));

        let reply = render(large, 100);
        assert!(apply_message(&mut reader, reply).is_none());
        let ImageState::Failed(error) = &reader.images.first().expect("oversized attachment").state
        else {
            panic!("a single oversized image must remain a visible error");
        };
        assert!(error.contains("exceeds"), "size diagnostic: {error}");
        assert!(
            graphics::hydrate_images(&mut reader).is_none(),
            "a failed image must not loop"
        );
    }
}
