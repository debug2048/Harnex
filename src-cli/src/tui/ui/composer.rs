use super::*;

pub(super) fn render_composer(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    let area = area.inner(Margin {
        horizontal: 1,
        vertical: 0,
    });
    let title = if app.submitting_input() {
        tr(" sending... ")
    } else if app.live_run_id().is_some() {
        if area.width < 70 {
            tr(" update ")
        } else {
            tr(" update current task ")
        }
    } else {
        tr(" message ")
    };
    let mut block = Block::default()
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .padding(Padding::horizontal(1))
        .style(theme.surface_style())
        .border_style(Style::default().fg(if app.overlay.is_some() {
            theme.border
        } else {
            theme.accent
        }))
        .title(Span::styled(title, Style::default().fg(theme.muted)));
    let inner = block.inner(area);
    app.editor_width.set(inner.width.max(1) as usize);
    let next_width = (area.width as usize).saturating_sub(title.width() + 5);
    let next = next_task_caption(app, next_width);
    block = block.title_top(
        Line::from(Span::styled(next, Style::default().fg(theme.secondary)))
            .alignment(Alignment::Right),
    );
    if app.composer.text.len() > 500 || app.composer.text.contains('\n') {
        let mut hint = tf!(
            " {} lines | {} chars | Ctrl+X → V preview ",
            " {} 行 | {} 字符 | Ctrl+X → V 全文预览 ",
            app.composer
                .text
                .bytes()
                .filter(|byte| *byte == b'\n')
                .count()
                + 1,
            app.composer.text.chars().count()
        );
        if area.width >= 100 {
            hint.push_str(tr("| Ctrl+X → E editor "));
        }
        block = block.title_bottom(Span::styled(
            truncate(&hint, area.width.saturating_sub(4) as usize),
            Style::default().fg(theme.muted),
        ));
    }
    frame.render_widget(block, area);
    let display = if app.composer.text.is_empty() {
        Text::from(Line::styled(
            if !app.agent_available {
                tr("Hint: ask a question...")
            } else if app.live_run_id().is_some() {
                tr("Hint: add to the current task...")
            } else {
                tr("Hint: describe a task...")
            },
            Style::default()
                .fg(theme.placeholder)
                .add_modifier(Modifier::ITALIC),
        ))
    } else {
        Text::raw(app.composer.text.clone())
    };
    let (cursor_row, cursor_col) =
        composer_cursor(&app.composer.text, app.composer.cursor, inner.width.max(1));
    let visible_start = cursor_row.saturating_sub(inner.height.saturating_sub(1));
    frame.render_widget(
        Paragraph::new(display)
            .style(theme.surface_style())
            .wrap(Wrap { trim: false })
            .scroll((visible_start, 0)),
        inner,
    );
    if app.overlay.is_none() {
        frame.set_cursor_position((
            inner.x + cursor_col.min(inner.width.saturating_sub(1)),
            inner.y
                + cursor_row
                    .saturating_sub(visible_start)
                    .min(inner.height.saturating_sub(1)),
        ));
    }
}

pub(super) fn composer_height(app: &App, width: u16) -> u16 {
    let inner = width.saturating_sub(6).max(1);
    let (rows, _) = composer_cursor(&app.composer.text, app.composer.text.len(), inner);
    rows.saturating_add(3).clamp(3, 10)
}

pub(super) fn composer_cursor(text: &str, cursor: usize, width: u16) -> (u16, u16) {
    let mut row = 0_u16;
    let mut col = 0_u16;
    for grapheme in text[..cursor.min(text.len())].graphemes(true) {
        if grapheme == "\n" {
            row = row.saturating_add(1);
            col = 0;
            continue;
        }
        let grapheme_width = UnicodeWidthStr::width(grapheme) as u16;
        if col > 0 && col.saturating_add(grapheme_width) > width {
            row = row.saturating_add(1);
            col = 0;
        }
        col = col.saturating_add(grapheme_width);
    }
    (row, col)
}
