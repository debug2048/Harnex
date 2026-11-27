use super::*;

pub(super) fn task_status_style(status: &str, theme: Theme) -> Style {
    Style::default().fg(match status {
        "FAILED" => theme.danger,
        "INCOMPLETE" | "CANCELLED" | "EXPIRED" => theme.warning,
        "COMPLETED" => theme.success,
        "READY" => theme.secondary,
        _ => theme.accent,
    })
}

pub(super) fn rail_field(
    label: &str,
    value: &str,
    width: u16,
    theme: Theme,
    value_style: Style,
) -> Line<'static> {
    let label = truncate(label, width.saturating_sub(2) as usize);
    let value = truncate(value, (width as usize).saturating_sub(label.width() + 1));
    let gap = " ".repeat(
        (width as usize)
            .saturating_sub(label.width() + value.width())
            .max(1),
    );
    Line::from(vec![
        Span::styled(format!("{label}{gap}"), Style::default().fg(theme.muted)),
        Span::styled(value, value_style),
    ])
}

pub(super) fn render_rail(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    let block = Block::default()
        .borders(Borders::LEFT)
        .border_style(Style::default().fg(theme.border))
        .style(theme.surface_style());
    let inner = block.inner(area).inner(Margin {
        horizontal: 1,
        vertical: 1,
    });
    frame.render_widget(block, area);
    if inner.is_empty() {
        return;
    }
    let limit = inner.height as usize;
    let value_style = Style::default().fg(theme.foreground);
    let field =
        |label: &str, value: &str| rail_field(label, value, inner.width, theme, value_style);
    let usage = app.usage().filter(|usage| {
        usage.total > 0 || usage.prompt > 0 || usage.completion > 0 || usage.complete
    });
    let usage_rows = if usage.is_some() { 6 } else { 2 };
    let show_model = limit >= 2 + usage_rows + 2;
    // Reserve the numeric rows before spending space on details or blank lines.
    let mut spare = limit.saturating_sub(2 + usage_rows + if show_model { 2 } else { 0 });
    let mut take = |rows: usize, wanted: bool| {
        if wanted && spare >= rows {
            spare -= rows;
            true
        } else {
            false
        }
    };
    let activity = if !app.interactions.is_empty() {
        Some(tf!("Needs you: {}", "待你处理：{}", app.interactions.len()))
    } else {
        app.current_activity()
    };
    let show_activity = take(1, activity.is_some());
    let queued = app
        .run
        .as_ref()
        .map(|run| run.pending_input_count)
        .unwrap_or(0);
    let show_queued = take(1, queued > 0);
    let show_usage_note = take(1, usage.is_some());
    let show_effort = take(1, show_model);
    let model = if app.run.is_some() {
        app.actual_model()
    } else {
        app.selected_model
            .clone()
            .unwrap_or_else(|| tr("auto").to_string())
    };
    let model_lines = textwrap::wrap(&model, inner.width as usize);
    let show_second_model_line = take(1, show_model && model_lines.len() > 1);
    let model_spacing = take(1, show_model);
    let usage_spacing = take(1, true);
    let provider = if let Some(run) = app.run.as_ref() {
        run.actual_provider
            .as_deref()
            .or(run.requested_provider.as_deref())
            .or_else(|| run.execution_spec["text"]["provider"].as_str())
    } else {
        app.selected_provider.as_deref()
    };
    let show_provider = take(1, show_model && provider.is_some());
    let show_cache_write = take(1, usage.is_some_and(|usage| usage.cache_write_input > 0));
    let show_reasoning = take(1, usage.is_some_and(|usage| usage.reasoning > 0));
    let show_goal = take(4, app.goal.is_some());
    let mut lines = vec![
        section(tr("CURRENT TASK"), theme),
        rail_field(
            tr("status"),
            tr(app.run_status()),
            inner.width,
            theme,
            task_status_style(app.run_status(), theme).add_modifier(Modifier::BOLD),
        ),
    ];
    if show_activity {
        lines.push(Line::styled(
            truncate(activity.as_deref().unwrap(), inner.width as usize),
            Style::default().fg(if app.interactions.is_empty() {
                theme.accent
            } else {
                theme.warning
            }),
        ));
    }
    if show_queued {
        lines.push(field(tr("Queued msgs"), &queued.to_string()));
    }
    if show_model {
        if model_spacing {
            lines.push(Line::raw(""));
        }
        lines.push(section(
            tr(if app.run.is_some() {
                "THIS TASK MODEL"
            } else {
                "NEXT TASK CONFIG"
            }),
            theme,
        ));
        let row_count = if show_second_model_line { 2 } else { 1 };
        for (index, part) in model_lines.iter().take(row_count).enumerate() {
            let text = if index + 1 == row_count && model_lines.len() > row_count {
                truncate(&format!("{part}..."), inner.width as usize)
            } else {
                part.to_string()
            };
            lines.push(Line::styled(text, value_style.add_modifier(Modifier::BOLD)));
        }
        if show_provider {
            lines.push(field(tr("Provider"), provider.unwrap()));
        }
        if show_effort {
            // This is the task's requested configuration, not the next task's selection.
            let effort = app
                .run
                .as_ref()
                .map(|run| {
                    run.execution_spec["text"]["reasoningEffort"]
                        .as_str()
                        .unwrap_or("auto")
                })
                .unwrap_or(app.selected_effort.as_str());
            lines.push(field(tr("Reasoning effort"), tr(effort)));
        }
    }
    if usage_spacing {
        lines.push(Line::raw(""));
    }
    lines.push(section(tr("RUN USAGE"), theme));
    if let Some(usage) = usage {
        lines.extend([
            rail_field(
                tr("total"),
                &format_tokens(usage.total),
                inner.width,
                theme,
                value_style.add_modifier(Modifier::BOLD),
            ),
            field(tr("Input"), &format_tokens(usage.prompt)),
            field(tr("Output"), &format_tokens(usage.completion)),
            field(tr("Cache read"), &format_tokens(usage.cached_input)),
            field(
                tr("Hit rate"),
                &usage
                    .cache_hit_rate()
                    .map(|rate| format!("{rate:.1}%"))
                    .unwrap_or_else(|| "--".into()),
            ),
        ]);
        if show_cache_write {
            lines.push(field(
                tr("Cache write"),
                &format_tokens(usage.cache_write_input),
            ));
        }
        if show_reasoning {
            lines.push(field(tr("reasoning"), &format_tokens(usage.reasoning)));
        }
        if show_usage_note {
            lines.push(Line::styled(
                tr(if usage.complete {
                    "Usage reported"
                } else {
                    "Reported usage so far"
                }),
                Style::default().fg(theme.muted),
            ));
        }
    } else {
        lines.push(Line::styled(
            tr(if app.run.is_none() {
                "Usage appears after a task"
            } else if app.live_run_id().is_some() {
                "Awaiting usage"
            } else {
                "No usage reported"
            }),
            Style::default().fg(theme.muted),
        ));
    }
    if show_goal {
        let goal = app.goal.as_ref().unwrap();
        lines.extend([
            Line::raw(""),
            section(tr("GOAL"), theme),
            field(tr("status"), tr(&goal.status)),
            Line::styled(truncate(&goal.objective, inner.width as usize), value_style),
        ]);
    }
    frame.render_widget(Paragraph::new(lines).style(theme.surface_style()), inner);
}

pub(super) fn section(label: &str, theme: Theme) -> Line<'static> {
    Line::styled(
        label.to_string(),
        Style::default()
            .fg(theme.secondary)
            .add_modifier(Modifier::BOLD),
    )
}

pub(super) fn format_tokens(value: u64) -> String {
    let digits = value.to_string();
    let mut text = String::new();
    for (index, character) in digits.chars().enumerate() {
        if index > 0 && (digits.len() - index) % 3 == 0 {
            text.push(',');
        }
        text.push(character);
    }
    text
}

pub(super) fn fact(label: &str, value: &str, theme: Theme) -> Line<'static> {
    let padding = " ".repeat(14usize.saturating_sub(UnicodeWidthStr::width(label)));
    Line::from(vec![
        Span::styled(
            format!("{label}{padding}"),
            Style::default().fg(theme.muted),
        ),
        Span::styled(truncate(value, 16), Style::default().fg(theme.foreground)),
    ])
}

pub(super) fn next_task_caption(app: &App, width: usize) -> String {
    let keys = if width >= 76 { " | F2/F3" } else { "" };
    let suffix = format!(" | {}: {}{keys} ", tr("effort"), tr(&app.selected_effort));
    let mut prefix = format!(" {}: ", tr("Next task model"));
    if prefix.width() + suffix.width() + 3 > width {
        prefix = format!(" {}: ", tr("Next model"));
    }
    if prefix.width() + suffix.width() + 3 > width {
        return truncate(tr("F2 model | F3 effort"), width);
    }
    let model = app.selected_model.as_deref().unwrap_or(tr("auto"));
    let model_width = width
        .saturating_sub(prefix.width() + suffix.width())
        .min(48);
    format!("{prefix}{}{suffix}", truncate(model, model_width))
}
