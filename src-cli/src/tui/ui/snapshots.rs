use super::*;

pub(super) fn render_snapshots(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &SnapshotsState,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Restore points"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = vec![
        Line::styled(
            tr("Restore is refused while a Run is active; branch remains safe."),
            Style::default().fg(theme.muted),
        ),
        Line::raw(""),
    ];
    for (index, snapshot) in state.snapshots.iter().enumerate() {
        let selected = index == state.selected;
        let style = if selected {
            theme.selection_style()
        } else {
            Style::default().fg(theme.foreground)
        };
        lines.push(Line::from(vec![
            Span::styled(if selected { "> " } else { "  " }, style),
            Span::styled(
                format!(
                    "#{:<4} {:<12}",
                    snapshot.seq,
                    truncate(tr(&snapshot.kind), 11)
                ),
                style,
            ),
            Span::styled(truncate(&snapshot.label, 28), style),
            Span::styled(
                tf!("  {} msgs", "  {} 条消息", snapshot.msg_count),
                if selected {
                    style
                } else {
                    Style::default().fg(theme.muted)
                },
            ),
        ]));
    }
    if state.snapshots.is_empty() {
        lines.push(Line::styled(
            tr("No restore points"),
            Style::default().fg(theme.muted),
        ));
    } else {
        lines.extend([
            Line::raw(""),
            Line::styled(
                tr("c conversation | r conversation + files | b branch | Esc back"),
                Style::default().fg(theme.accent),
            ),
        ]);
    }
    frame.render_widget(Paragraph::new(lines), inner);
}

pub(super) fn render_restore(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &RestoreState,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Confirm restore"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = vec![
        fact(
            tr("snapshot"),
            &format!("#{} {}", state.snapshot.seq, state.snapshot.label),
            theme,
        ),
        fact(tr("mode"), tr(&state.plan.mode), theme),
        fact(tr("coverage"), tr(&state.plan.file_coverage), theme),
        fact(tr("files"), &state.plan.files.len().to_string(), theme),
        fact(
            tr("conflicts"),
            &state.plan.conflicts.len().to_string(),
            theme,
        ),
        Line::raw(""),
    ];
    for conflict in state.plan.conflicts.iter().take(8) {
        lines.push(Line::from(vec![
            Span::styled("! ", Style::default().fg(theme.warning)),
            Span::styled(conflict.path.clone(), Style::default().fg(theme.foreground)),
            Span::styled(
                format!("  {}", conflict.reason.as_deref().unwrap_or(tr("conflict"))),
                Style::default().fg(theme.muted),
            ),
        ]));
    }
    for warning in state.plan.warnings.iter().take(5) {
        lines.push(Line::styled(
            format!("! {warning}"),
            Style::default().fg(theme.warning),
        ));
    }
    lines.extend([
        Line::raw(""),
        Line::styled(
            tr("Enter restore | Esc back"),
            Style::default().fg(theme.accent),
        ),
    ]);
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}
