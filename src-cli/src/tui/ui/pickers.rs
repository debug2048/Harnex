use super::*;

pub(super) fn picker_title(kind: &super::super::app::PickerKind) -> &str {
    use super::super::app::PickerKind;
    match kind {
        PickerKind::InputHistory => tr("Input history"),
        PickerKind::CommandGroup(group) => tr(group.title()),
        PickerKind::Commands => tr("Commands"),
        PickerKind::Language => tr("Language / 语言"),
        PickerKind::Themes => tr("Theme"),
        PickerKind::Permissions => tr("Permission mode"),
        PickerKind::Threads => tr("Threads"),
        PickerKind::Files => tr("Reference a file"),
        PickerKind::Models => tr("Choose model"),
        PickerKind::Efforts => tr("Reasoning effort"),
        PickerKind::InputKeys => tr("Newline and send keys"),
        PickerKind::Skills => tr("Reference a skill"),
        PickerKind::Toolsets => tr("Choose toolset"),
        PickerKind::Slash => tr("Slash commands"),
    }
}

pub(super) fn render_picker(
    frame: &mut Frame<'_>,
    area: Rect,
    picker: &PickerState,
    app: &App,
    theme: Theme,
) {
    use super::super::app::{CommandGroup, PickerKind};
    frame.render_widget(Clear, area);
    let mut path = app
        .navigation
        .iter()
        .filter_map(|overlay| match overlay {
            Overlay::Picker(parent) => Some(picker_title(&parent.kind)),
            _ => None,
        })
        .collect::<Vec<_>>();
    path.push(picker_title(&picker.kind));
    let title = truncate(&path.join(" > "), area.width.saturating_sub(4) as usize);
    let block = overlay_block(&title, theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let scope = match picker.kind {
        PickerKind::InputKeys => tr("Text input only; Enter still confirms menus").into(),
        PickerKind::InputHistory => tr("Enter restores the draft; it does not send").to_string(),
        PickerKind::Models => tr("Ctrl+F favorite | F3 effort | Shift+F2 recent").to_string(),
        PickerKind::Efforts => {
            if app.models_loading {
                tr("Loading model capabilities...").into()
            } else if !app.models_ready {
                tr("Capabilities unavailable; reopen F3 to retry").into()
            } else if let Some(model) = app.selected_catalog_model() {
                if app.effort_choices().is_empty() {
                    tr("This model has no selectable reasoning levels").into()
                } else if app.agent_available && model.function_tool_reasoning_effort.is_some() {
                    tf!(
                        "{} | tool mode requires {}",
                        "{} | 工具模式仅支持 {}",
                        model.model,
                        model.function_tool_reasoning_effort.as_deref().unwrap()
                    )
                } else {
                    let default = if model.default_reasoning_effort.is_empty() {
                        "auto"
                    } else {
                        &model.default_reasoning_effort
                    };
                    tf!(
                        "{} | default: {} | next task",
                        "{} | 默认：{} | 下次任务生效",
                        model.model,
                        default
                    )
                }
            } else {
                tr("Choose a model with F2 first").into()
            }
        }
        PickerKind::CommandGroup(CommandGroup::Conversation) => {
            tf!("Conversation: {}", "会话：{}", app.thread_label())
        }
        PickerKind::CommandGroup(CommandGroup::Task) => {
            tf!("Task: {}", "任务：{}", tr(app.run_status()))
        }
        PickerKind::Slash => tr("Choose a command, then add its arguments").to_string(),
        PickerKind::Commands => tr("Browse by scope, or type to search all commands").to_string(),
        _ => String::new(),
    };
    let mut lines = vec![
        filled_line(
            Line::from(vec![
                Span::styled(
                    if matches!(picker.kind, PickerKind::Slash) {
                        "/ "
                    } else {
                        "> "
                    },
                    Style::default().fg(theme.accent),
                ),
                Span::styled(
                    if picker.query.is_empty() {
                        tr("Search commands").to_string()
                    } else {
                        picker.query.clone()
                    },
                    Style::default().fg(if picker.query.is_empty() {
                        theme.secondary
                    } else {
                        theme.foreground
                    }),
                ),
            ]),
            inner.width,
            Style::default().fg(theme.foreground).bg(theme.inset),
        ),
        Line::styled(
            truncate(&scope, inner.width as usize),
            Style::default().fg(theme.muted),
        ),
        Line::raw(""),
    ];
    let entries = app.picker_entries(picker);
    let selected_reason = entries.get(picker.selected).and_then(|(id, _)| {
        matches!(
            picker.kind,
            PickerKind::Commands | PickerKind::CommandGroup(_)
        )
        .then(|| app.command_reason(id))
        .flatten()
    });
    let visible = usize::from(inner.height.saturating_sub(4)).max(1);
    let start = picker.selected.saturating_sub(visible - 1);
    for (index, (id, label)) in entries.into_iter().enumerate().skip(start).take(visible) {
        let selected = index == picker.selected;
        let palette = matches!(
            picker.kind,
            PickerKind::Commands | PickerKind::CommandGroup(_)
        );
        let disabled = palette && app.command_reason(&id).is_some();
        let style = if selected {
            theme.selection_style()
        } else if disabled {
            Style::default().fg(theme.muted)
        } else {
            Style::default().fg(theme.foreground)
        };
        let mut spans = vec![Span::styled(if selected { "> " } else { "  " }, style)];
        let budget = inner.width.saturating_sub(2) as usize;
        if matches!(picker.kind, PickerKind::Slash) {
            let command = format!("/{id}  ");
            spans.push(Span::styled(
                command.clone(),
                style.add_modifier(Modifier::BOLD),
            ));
            spans.push(Span::styled(
                truncate(
                    &label,
                    budget.saturating_sub(UnicodeWidthStr::width(command.as_str())),
                ),
                style,
            ));
        } else if palette {
            let suffix = if disabled {
                tr(" (unavailable)")
            } else if matches!(id.as_str(), "conversation" | "task" | "display") {
                " >"
            } else {
                ""
            };
            spans.push(Span::styled(
                truncate(
                    &label,
                    budget.saturating_sub(UnicodeWidthStr::width(suffix)),
                ),
                style,
            ));
            spans.push(Span::styled(suffix, style));
        } else {
            let current = (matches!(picker.kind, PickerKind::Permissions)
                && id == app.permission_mode)
                || (matches!(picker.kind, PickerKind::Themes) && id == app.theme_name)
                || (matches!(picker.kind, PickerKind::Efforts) && id == app.selected_effort)
                || (matches!(picker.kind, PickerKind::InputKeys) && id == app.input_keys.id())
                || (matches!(picker.kind, PickerKind::Models)
                    && id
                        == format!(
                            "{}:{}",
                            app.selected_provider.as_deref().unwrap_or(""),
                            app.selected_model.as_deref().unwrap_or("")
                        ));
            let suffix = if current { tr(" (current)") } else { "" };
            spans.push(Span::styled(
                truncate(&format!("{label}{suffix}"), budget),
                style,
            ));
        }
        lines.push(filled_line(Line::from(spans), inner.width, style));
    }
    if lines.len() == 3 {
        lines.push(Line::styled(
            if matches!(picker.kind, PickerKind::Threads) && picker.query.is_empty() {
                tr("No conversations yet. Esc returns to your draft.")
            } else {
                tr("No matches")
            },
            Style::default().fg(theme.muted),
        ));
    }
    let body = Rect {
        height: inner.height.saturating_sub(1),
        ..inner
    };
    frame.render_widget(Paragraph::new(lines), body);
    let hint = selected_reason
        .map(tr)
        .unwrap_or_else(|| tr("Up/Down select | Enter confirm | Esc back"));
    frame.render_widget(
        Paragraph::new(truncate(hint, inner.width as usize)).style(Style::default().fg(
            if selected_reason.is_some() {
                theme.warning
            } else {
                theme.muted
            },
        )),
        Rect::new(inner.x, inner.bottom().saturating_sub(1), inner.width, 1),
    );
}
