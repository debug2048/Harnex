use super::*;

pub(super) fn render_run_inputs(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &RunInputsState,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Run inputs"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = vec![
        Line::styled(
            tr("Updates to this task and messages to run after completion"),
            Style::default().fg(theme.muted),
        ),
        Line::raw(""),
    ];
    for (index, input) in state.inputs.iter().enumerate() {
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
                    "#{:<3} {:<12} {:<18}",
                    input.sequence,
                    if input.mode == "QUEUE" {
                        tr("After task")
                    } else {
                        tr("Update")
                    },
                    match input.status.as_str() {
                        "QUEUED" => tr("Waiting"),
                        "APPLYING" => tr("Processing"),
                        "APPLIED" => tr("Delivered"),
                        "HELD" => tr("On hold"),
                        "CANCELLED" => tr("Not applied"),
                        "REJECTED" => tr("Could not deliver"),
                        "SUPERSEDED" => tr("Replaced"),
                        _ => tr("Pending"),
                    }
                ),
                style,
            ),
            Span::styled(truncate(&input.text.replace('\n', " ↵ "), 42), style),
        ]));
        if selected {
            if let Some(reason) = input.terminal_reason.as_deref() {
                lines.push(Line::styled(
                    format!("    {reason}"),
                    Style::default().fg(theme.muted),
                ));
            }
        }
    }
    if state.inputs.is_empty() {
        lines.push(Line::styled(
            tr("No inputs for this run"),
            Style::default().fg(theme.muted),
        ));
    } else {
        lines.extend([
            Line::raw(""),
            Line::styled(
                tr("Up/Down select | d withdraw queued/held | Esc back"),
                Style::default().fg(theme.muted),
            ),
        ]);
    }
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}

pub(super) fn render_goal(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &GoalState,
    input_keys: InputKeys,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Goal"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let goal = &state.goal;
    let mut lines = vec![
        Line::styled(
            goal.objective.clone(),
            Style::default()
                .fg(theme.foreground)
                .add_modifier(Modifier::BOLD),
        ),
        Line::raw(""),
        fact(tr("status"), tr(&goal.status), theme),
        fact(tr("runs"), &goal.run_ids.len().to_string(), theme),
        fact(
            tr("turn budget"),
            &goal.budget.max_goal_turns.to_string(),
            theme,
        ),
        fact(
            tr("token budget"),
            &format_count(goal.budget.token_budget),
            theme,
        ),
    ];
    if goal.budget.cost_budget > 0.0 {
        lines.push(fact(
            tr("cost budget"),
            &format!("${:.4}", goal.budget.cost_budget),
            theme,
        ));
    }
    if state.reviewing {
        lines.extend([
            Line::raw(""),
            Line::from(vec![
                Span::styled(tr("feedback > "), Style::default().fg(theme.accent)),
                Span::raw(state.feedback.text.clone()),
            ]),
            Line::styled(
                tr(input_keys.submit_hint()),
                Style::default().fg(theme.muted),
            ),
        ]);
    } else {
        lines.extend([
            Line::raw(""),
            Line::styled(
                tr("p pause | r resume | c cancel | a confirm review | f feedback | Esc back"),
                Style::default().fg(theme.accent),
            ),
        ]);
    }
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}

pub(super) fn render_todos(
    frame: &mut Frame<'_>,
    area: Rect,
    todos: &[super::super::api::TodoView],
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Todo progress"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = Vec::new();
    for todo in todos {
        let (symbol, color) = match todo.status.as_str() {
            "completed" => ("✓", theme.success),
            "in_progress" => ("*", theme.accent),
            _ => ("o", theme.muted),
        };
        lines.push(Line::from(vec![
            Span::styled(format!("{symbol} "), Style::default().fg(color)),
            Span::styled(
                if todo.status == "in_progress" {
                    todo.active_form
                        .clone()
                        .unwrap_or_else(|| todo.content.clone())
                } else {
                    todo.content.clone()
                },
                Style::default().fg(theme.foreground),
            ),
        ]));
    }
    if todos.is_empty() {
        lines.push(Line::styled(
            tr("No todos"),
            Style::default().fg(theme.muted),
        ));
    }
    lines.extend([
        Line::raw(""),
        Line::styled(tr("Esc back"), Style::default().fg(theme.muted)),
    ]);
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}

pub(super) fn render_context(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Context"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let mut lines = vec![
        fact(tr("workspace"), &app.workspace.name, theme),
        fact(tr("root"), &truncate(&app.workspace.root, 52), theme),
        fact(tr("thread"), app.thread_label(), theme),
        fact(tr("model"), &app.actual_model(), theme),
        fact(
            tr("mode"),
            if app.agent_available {
                tr(&app.permission_mode)
            } else {
                tr("Conversation")
            },
            theme,
        ),
        fact(
            tr("toolsets"),
            &if app.selected_toolsets.is_empty() {
                tr("default").to_string()
            } else {
                app.selected_toolsets.join(",")
            },
            theme,
        ),
        fact(
            tr("runtime"),
            if app.attached {
                tr("attached client")
            } else {
                tr("owned domain")
            },
            theme,
        ),
    ];
    if let Some(usage) = app.usage() {
        lines.extend([
            Line::raw(""),
            section(tr("USAGE"), theme),
            fact(tr("prompt"), &format_count(usage.prompt), theme),
            fact(tr("completion"), &format_count(usage.completion), theme),
            fact(tr("cached"), &format_count(usage.cached_input), theme),
            fact(tr("reasoning"), &format_count(usage.reasoning), theme),
            fact(tr("total"), &format_count(usage.total), theme),
            fact(
                tr("complete"),
                if usage.complete {
                    tr("yes")
                } else {
                    tr("partial")
                },
                theme,
            ),
        ]);
    }
    lines.extend([
        Line::raw(""),
        Line::styled(tr("Esc back"), Style::default().fg(theme.muted)),
    ]);
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}
