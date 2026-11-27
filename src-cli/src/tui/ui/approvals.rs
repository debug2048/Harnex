use super::*;

pub(super) fn render_interaction(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &InteractionState,
    input_keys: InputKeys,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let title = match state.interaction.kind.as_str() {
        "approval" => tr("Approval required"),
        "plan_review" => tr("Plan review"),
        _ => tr("Question"),
    };
    let block = overlay_block(title, theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let payload = &state.interaction.payload;
    let mut lines = Vec::new();
    if state.interaction.kind == "approval" {
        let tool = payload
            .get("toolName")
            .and_then(serde_json::Value::as_str)
            .unwrap_or(tr("tool"));
        let arguments = payload
            .get("arguments")
            .and_then(serde_json::Value::as_str)
            .unwrap_or("");
        lines.push(Line::styled(
            tool.to_string(),
            Style::default()
                .fg(theme.foreground)
                .add_modifier(Modifier::BOLD),
        ));
        lines.push(Line::raw(""));
        for line in textwrap::wrap(arguments, inner.width.saturating_sub(2).max(10) as usize) {
            lines.push(filled_line(
                Line::styled(
                    line.into_owned(),
                    Style::default().fg(theme.foreground).bg(theme.inset),
                ),
                inner.width,
                Style::default().bg(theme.inset),
            ));
        }
        lines.push(Line::raw(""));
        let outside_write = payload
            .get("outsideWrite")
            .and_then(serde_json::Value::as_bool)
            .unwrap_or(false);
        let mut actions = vec![
            Span::styled(tr("a allow once"), theme.selection_style()),
            Span::raw("  "),
        ];
        if !outside_write {
            actions.extend([
                Span::styled(
                    tr("w allow this tool"),
                    Style::default().fg(theme.foreground),
                ),
                Span::raw("  "),
            ]);
        }
        actions.push(Span::styled(
            tr("d deny"),
            Style::default().fg(theme.foreground),
        ));
        let body = Rect {
            height: inner.height.saturating_sub(2),
            ..inner
        };
        let paragraph = Paragraph::new(lines).wrap(Wrap { trim: false });
        let max_scroll = paragraph
            .line_count(body.width)
            .saturating_sub(body.height as usize)
            .min(u16::MAX as usize) as u16;
        frame.render_widget(paragraph.scroll((state.scroll.min(max_scroll), 0)), body);
        frame.render_widget(
            Paragraph::new(Line::from(actions)),
            Rect::new(inner.x, inner.bottom().saturating_sub(2), inner.width, 1),
        );
        frame.render_widget(
            Paragraph::new(tr("PgUp/PgDn details | Esc back"))
                .style(Style::default().fg(theme.muted)),
            Rect::new(inner.x, inner.bottom().saturating_sub(1), inner.width, 1),
        );
        return;
    } else {
        let body = payload
            .get(if state.interaction.kind == "plan_review" {
                "plan"
            } else {
                "question"
            })
            .and_then(serde_json::Value::as_str)
            .unwrap_or("");
        for line in body.lines() {
            lines.push(Line::styled(
                line.to_string(),
                Style::default().fg(theme.foreground),
            ));
        }
        if let Some(options) = payload.get("options").and_then(serde_json::Value::as_array) {
            lines.push(Line::raw(""));
            for (index, option) in options
                .iter()
                .filter_map(serde_json::Value::as_str)
                .enumerate()
            {
                lines.push(Line::from(vec![
                    Span::styled(
                        format!("{}  ", index + 1),
                        Style::default().fg(theme.accent),
                    ),
                    Span::raw(option.to_string()),
                ]));
            }
        }
        lines.push(Line::raw(""));
        if state.interaction.kind == "plan_review" && !state.rejecting {
            lines.push(Line::styled(
                tr("a/Enter approve | r reject with feedback"),
                Style::default().fg(theme.accent),
            ));
        } else {
            lines.push(Line::from(vec![
                Span::styled("> ", Style::default().fg(theme.accent)),
                Span::raw(state.input.text.clone()),
            ]));
            lines.push(Line::styled(
                tr(input_keys.submit_hint()),
                Style::default().fg(theme.muted),
            ));
        }
    }
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}
