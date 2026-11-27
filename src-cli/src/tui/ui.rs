mod chrome;
use chrome::*;
mod transcript;
use transcript::*;
mod rail;
use rail::*;
mod composer;
use composer::*;
mod dialogs;
use dialogs::*;
mod pickers;
use pickers::*;
mod approvals;
use approvals::*;
mod changes;
use changes::*;
mod tasks;
use tasks::*;
mod snapshots;
use snapshots::*;

use super::i18n::{text as tr, tf};
use super::shortcuts::InputKeys;
use ratatui::layout::{Alignment, Constraint, Layout, Margin, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span, Text};
use ratatui::widgets::{Block, BorderType, Borders, Clear, Padding, Paragraph, Wrap};
use ratatui::Frame;
use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

use super::app::{
    App, ChangesState, GoalState, InteractionState, Overlay, PickerState, RestoreState,
    RunInputsState, SnapshotsState, TimelineItem, TimelineKind, RAIL_MIN_WIDTH,
};

pub use super::theme::Theme;

pub fn draw(frame: &mut Frame<'_>, app: &App, theme: Theme) {
    if app.mouse.paint(frame.buffer_mut()) {
        let full = frame.area();
        let footer = Rect::new(full.x, full.bottom().saturating_sub(1), full.width, 1);
        frame.render_widget(
            Paragraph::new(tf!(
                "Selection | Right-click / Ctrl+C: copy | Esc: clear",
                "已选择 | 右键 / Ctrl+C：复制 | Esc：取消选择"
            ))
            .style(theme.base_style()),
            footer,
        );
        return;
    }
    let full = frame.area();
    frame.render_widget(Block::default().style(theme.base_style()), full);
    let area = Rect {
        width: full.width.saturating_sub(1),
        ..full
    };
    let composer_height = composer_height(app, area.width).min(area.height.saturating_sub(5));
    let rows = Layout::vertical([
        Constraint::Length(2),
        Constraint::Min(3),
        Constraint::Length(composer_height),
        Constraint::Length(1),
    ])
    .split(area);

    render_header(frame, rows[0], app, theme);
    let transcript = if full.width >= RAIL_MIN_WIDTH && app.details_open {
        let columns = Layout::horizontal([
            Constraint::Min(70),
            Constraint::Length((full.width / 4).clamp(31, 38)),
        ])
        .split(rows[1]);
        render_rail(frame, columns[1], app, theme);
        columns[0]
    } else {
        rows[1]
    };
    render_transcript(frame, transcript, app, theme);
    render_composer(frame, rows[2], app, theme);
    render_footer(frame, rows[3], app, theme);
    if let Some(overlay) = app.overlay.as_ref() {
        render_overlay(frame, area, overlay, app, theme);
    }
    let regions = if app.overlay.is_some() {
        vec![area]
    } else {
        vec![
            transcript.inner(Margin {
                horizontal: 2,
                vertical: 1,
            }),
            rows[2].inner(Margin {
                horizontal: 2,
                vertical: 1,
            }),
        ]
    };
    app.mouse.capture(frame.buffer_mut(), regions);
}

fn centered(area: Rect, width: u16, height: u16) -> Rect {
    let width = width
        .min(area.width.saturating_sub(2))
        .max(20)
        .min(area.width);
    let height = height
        .min(area.height.saturating_sub(2))
        .max(5)
        .min(area.height);
    Rect::new(
        area.x + area.width.saturating_sub(width) / 2,
        area.y + area.height.saturating_sub(height) / 2,
        width,
        height,
    )
}

fn centered_percent(area: Rect, width: u16, height: u16) -> Rect {
    centered(
        area,
        area.width.saturating_mul(width) / 100,
        area.height.saturating_mul(height) / 100,
    )
}

fn truncate(value: &str, max: usize) -> String {
    if UnicodeWidthStr::width(value) <= max {
        return value.to_string();
    }
    let suffix = ".".repeat(max.min(3));
    let budget = max.saturating_sub(suffix.len());
    let mut out = String::new();
    let mut width = 0;
    for grapheme in value.graphemes(true) {
        let next = UnicodeWidthStr::width(grapheme);
        if width + next > budget {
            break;
        }
        out.push_str(grapheme);
        width += next;
    }
    out.push_str(&suffix);
    out
}

fn format_count(value: u64) -> String {
    if value >= 1_000_000 {
        format!("{:.1}m", value as f64 / 1_000_000.0)
    } else if value >= 1_000 {
        format!("{:.1}k", value as f64 / 1_000.0)
    } else {
        value.to_string()
    }
}
