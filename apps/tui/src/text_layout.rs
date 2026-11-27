//! Grapheme-aware soft wrapping and stable text anchors.
use std::borrow::Cow;

use ratatui::style::Style;
use ratatui::text::{Line, Span};
use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

use crate::model::TextAnchor;

#[derive(Clone, Debug)]
pub struct VisualLine {
    pub line: Line<'static>,
    pub anchor: TextAnchor,
}

#[must_use]
pub fn wrap_lines(lines: &[Line<'static>], width: u16) -> Vec<VisualLine> {
    wrap_lines_bounded(lines, width, usize::MAX)
}

/// Materializes `lines` into the visual rows `wrap_lines` emits.
///
/// The anchors are dropped; every row fits `width`, so `Paragraph` can
/// paint them plainly — its own `WordWrapper` emits an unbreakable word
/// past the right edge instead of hard-wrapping it (09-I6-01).
#[must_use]
pub fn wrapped_lines(lines: &[Line<'static>], width: u16) -> Vec<Line<'static>> {
    wrap_lines(lines, width)
        .into_iter()
        .map(|row| row.line)
        .collect()
}

/// Wraps until `limit` visual rows exist; input beyond the limit is never
/// consumed, so bounded card previews never wrap a whole body.
#[must_use]
pub fn wrap_lines_bounded(lines: &[Line<'static>], width: u16, limit: usize) -> Vec<VisualLine> {
    if width == 0 || limit == 0 {
        return Vec::new();
    }
    let mut out = Vec::new();
    let last = lines.len().saturating_sub(1);
    for (logical, line) in lines.iter().enumerate() {
        if out.len() >= limit {
            break;
        }
        wrap_line(
            line,
            logical,
            usize::from(width),
            limit,
            logical == last,
            &mut out,
        );
    }
    out
}

fn wrap_line(
    line: &Line<'static>,
    logical: usize,
    width: usize,
    limit: usize,
    caret_row: bool,
    out: &mut Vec<VisualLine>,
) {
    let mut spans = Vec::new();
    let mut columns = 0;
    let mut offset = 0;
    let mut anchor = TextAnchor {
        line: logical,
        grapheme: 0,
    };
    for span in &line.spans {
        for grapheme in span.content.graphemes(true) {
            if out.len() >= limit {
                return;
            }
            if grapheme == "\n" {
                flush(&mut spans, anchor, out);
                columns = 0;
                offset += 1;
                anchor = TextAnchor {
                    line: logical,
                    grapheme: offset,
                };
                continue;
            }
            let text = printable(grapheme);
            let cells = UnicodeWidthStr::width(text.as_ref());
            let (wraps, placed) = grapheme_step(columns, cells, width);
            if wraps {
                flush(&mut spans, anchor, out);
                columns = 0;
                anchor = TextAnchor {
                    line: logical,
                    grapheme: offset,
                };
            }
            columns += placed;
            push_span(
                &mut spans,
                if cells > width { "□" } else { text.as_ref() },
                line.style.patch(span.style),
            );
            offset += 1;
        }
    }
    if out.len() < limit {
        flush(&mut spans, anchor, out);
        // The text ends exactly on the column boundary: `cursor_position`
        // reports the caret at the start of the next row, so the wrapped
        // layout must own that row — an empty tail line where the caret and
        // the next typed grapheme both live.
        if caret_row && columns == width && out.len() < limit {
            out.push(VisualLine {
                line: Line::default(),
                anchor,
            });
        }
    }
}
/// The rendered text of one styled grapheme — tab expansion and control
/// escaping included — so callers counting wrapped output see the same
/// graphemes `wrap_line` emitted.
pub(crate) fn printable(grapheme: &str) -> Cow<'_, str> {
    if grapheme == "\t" {
        Cow::Borrowed("    ")
    } else if grapheme.chars().any(char::is_control) {
        Cow::Owned(grapheme.escape_default().to_string())
    } else {
        Cow::Borrowed(grapheme)
    }
}
fn push_span(spans: &mut Vec<Span<'static>>, text: &str, style: Style) {
    if let Some(last) = spans.last_mut().filter(|last| last.style == style) {
        last.content.to_mut().push_str(text);
    } else {
        spans.push(Span::styled(text.to_owned(), style));
    }
}
fn flush(spans: &mut Vec<Span<'static>>, anchor: TextAnchor, out: &mut Vec<VisualLine>) {
    out.push(VisualLine {
        line: Line::from(std::mem::take(spans)),
        anchor,
    });
}
#[must_use]
pub fn anchor_row(lines: &[VisualLine], anchor: TextAnchor) -> usize {
    lines
        .partition_point(|line| line.anchor <= anchor)
        .saturating_sub(1)
}
#[must_use]
pub fn plain_lines(text: &str) -> Vec<Line<'static>> {
    text.split('\n')
        .map(|line| Line::raw(line.to_owned()))
        .collect()
}

/// The one grapheme-placement rule `wrap_line` and `cursor_position` share,
/// so a cursor can never land on a visual row the wrapper did not emit
/// (09-I6-05): a grapheme wider than the whole column renders as `□` — a
/// single cell — and any grapheme that would overflow a non-empty row starts
/// the next visual row. Returns `(breaks_the_row, cells_placed)`.
const fn grapheme_step(columns: usize, cells: usize, width: usize) -> (bool, usize) {
    (
        columns > 0 && columns + cells > width,
        if cells > width { 1 } else { cells },
    )
}

/// Maps a byte cursor to wrapped coordinates, including a new row at an exact wrap boundary.
#[must_use]
pub fn cursor_position(prefix: &str, width: u16) -> (usize, usize) {
    let mut row = 0;
    let mut col = 0;
    let width = usize::from(width.max(1));
    for grapheme in prefix.graphemes(true) {
        if grapheme == "\n" {
            row += 1;
            col = 0;
            continue;
        }
        let cells = UnicodeWidthStr::width(printable(grapheme).as_ref());
        let (wraps, placed) = grapheme_step(col, cells, width);
        if wraps {
            row += 1;
            col = 0;
        }
        col += placed;
    }
    if col == width {
        (row + 1, 0)
    } else {
        (row, col)
    }
}

/// Resolves the byte offset on `target` visual row closest in display column to `(row, col)`
/// in a single O(G) pass over `text`.
#[must_use]
pub(crate) fn move_cursor_row(
    text: &str,
    cursor_byte: usize,
    width: u16,
    delta: i32,
) -> Option<usize> {
    let prefix = text.get(..cursor_byte).unwrap_or(text);
    let (cur_row, cur_col) = cursor_position(prefix, width);
    let target = cur_row.saturating_add_signed(delta as isize);
    let width = usize::from(width.max(1));
    let mut row = 0_usize;
    let mut col = 0_usize;
    let mut best: Option<(usize, usize)> = None;
    for (byte, grapheme) in text.grapheme_indices(true) {
        let (line, column) = if col == width {
            (row + 1, 0)
        } else {
            (row, col)
        };
        if line == target {
            let distance = column.abs_diff(cur_col);
            if best.is_none_or(|(best_dist, _)| distance < best_dist) {
                best = Some((distance, byte));
            }
        } else if line > target {
            break;
        }
        if grapheme == "\n" {
            row += 1;
            col = 0;
            continue;
        }
        let cells = UnicodeWidthStr::width(printable(grapheme).as_ref());
        let (wraps, placed) = grapheme_step(col, cells, width);
        if wraps {
            row += 1;
            col = 0;
        }
        col += placed;
    }
    let (end_line, end_col) = if col == width {
        (row + 1, 0)
    } else {
        (row, col)
    };
    if end_line == target {
        let distance = end_col.abs_diff(cur_col);
        if best.is_none_or(|(best_dist, _)| distance < best_dist) {
            best = Some((distance, text.len()));
        }
    }
    best.map(|(_, byte)| byte)
}
