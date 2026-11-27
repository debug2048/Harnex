use super::*;

pub(super) fn render_changes(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &ChangesState,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    if let Some(diff) = state.diff.as_ref() {
        let diff_title = tf!("Diff | {}", "差异 | {}", truncate(&diff.path, 60));
        let block = overlay_block(&diff_title, theme);
        let inner = block.inner(area).inner(Margin {
            horizontal: 1,
            vertical: 1,
        });
        frame.render_widget(block, area);
        let mut lines = vec![
            Line::from(vec![
                Span::styled(
                    format!("+{}", diff.added),
                    Style::default().fg(theme.success),
                ),
                Span::raw("  "),
                Span::styled(
                    format!("-{}", diff.removed),
                    Style::default().fg(theme.danger),
                ),
                if diff.truncated {
                    Span::styled(tr("  truncated"), Style::default().fg(theme.warning))
                } else {
                    Span::raw("")
                },
            ]),
            Line::raw(""),
        ];
        if diff.binary || !diff.available {
            lines.push(Line::styled(
                tr("Binary or unavailable diff"),
                Style::default().fg(theme.warning),
            ));
        } else {
            for source in diff.unified_diff.lines() {
                let style = if source.starts_with('+') && !source.starts_with("+++") {
                    Style::default().fg(theme.success)
                } else if source.starts_with('-') && !source.starts_with("---") {
                    Style::default().fg(theme.danger)
                } else if source.starts_with("@@") {
                    Style::default().fg(theme.accent)
                } else {
                    Style::default().fg(theme.foreground)
                };
                lines.push(Line::styled(source.to_string(), style));
            }
        }
        frame.render_widget(
            Paragraph::new(lines)
                .wrap(Wrap { trim: false })
                .scroll((state.scroll, 0)),
            inner,
        );
        return;
    }

    let block = overlay_block(tr("This run's changes"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = vec![
        Line::styled(
            tf!(
                "{} | {} files",
                "{} | {} 个文件",
                state.view.repository_type,
                state.view.entries.len()
            ),
            Style::default().fg(theme.muted),
        ),
        Line::raw(""),
    ];
    for (index, entry) in state.view.entries.iter().enumerate() {
        let selected = index == state.selected;
        let style = if selected {
            theme.selection_style()
        } else {
            Style::default().fg(theme.foreground)
        };
        lines.push(Line::from(vec![
            Span::styled(if selected { "> " } else { "  " }, style),
            Span::styled(format!("{:<9}", tr(&entry.status)), style),
            Span::styled(
                truncate(&entry.path, inner.width.saturating_sub(28) as usize),
                style,
            ),
            Span::styled(
                format!("  +{} -{}", entry.added, entry.removed),
                if selected {
                    style
                } else {
                    Style::default().fg(theme.muted)
                },
            ),
        ]));
    }
    if state.view.entries.is_empty() {
        lines.push(Line::styled(
            tr("No files changed by this run"),
            Style::default().fg(theme.muted),
        ));
    } else {
        lines.push(Line::raw(""));
        lines.push(Line::styled(
            tr("Up/Down select | Enter diff | Esc back"),
            Style::default().fg(theme.muted),
        ));
    }
    frame.render_widget(Paragraph::new(lines), inner);
}
