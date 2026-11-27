use super::*;

pub(super) fn render_overlay(
    frame: &mut Frame<'_>,
    area: Rect,
    overlay: &Overlay,
    app: &App,
    theme: Theme,
) {
    let area = match overlay {
        Overlay::Text(_) => centered_percent(area, 94, 92),
        Overlay::Help => centered(area, 88, 28),
        Overlay::Picker(picker) => centered(
            area,
            78,
            (app.picker_entries(picker).len().min(13) as u16 + 8).max(10),
        ),
        Overlay::Changes(_) => centered_percent(area, 90, 86),
        Overlay::RunInputs(_) => centered_percent(area, 78, 70),
        Overlay::Snapshots(_) => centered_percent(area, 82, 78),
        Overlay::Restore(_) => centered_percent(area, 82, 76),
        Overlay::Interaction(state) if state.interaction.kind == "approval" => {
            let width = 76.min(area.width.saturating_sub(2));
            let arguments = state.interaction.payload["arguments"]
                .as_str()
                .unwrap_or("");
            let lines = textwrap::wrap(arguments, width.saturating_sub(8).max(1) as usize).len();
            centered(
                area,
                width,
                (lines.saturating_add(9).min(u16::MAX as usize) as u16).max(11),
            )
        }
        Overlay::Interaction(_) | Overlay::Goal(_) => centered_percent(area, 82, 72),
        Overlay::Todos(_) => centered(area, 72, 22),
        Overlay::Context => centered(area, 76, 22),
        _ => centered(area, 68, 9),
    };
    match overlay {
        Overlay::Loading(_) => render_confirm(frame, area, tr("Loading"), tr("Loading..."), tr("Esc back"), theme),
        Overlay::Help => render_help(frame, area, &app.help_scroll, app.input_keys, theme),
        Overlay::Text(state) => render_text_view(frame, area, state, theme),
        Overlay::Picker(picker) => render_picker(frame, area, picker, app, theme),
        Overlay::Interaction(state) => {
            render_interaction(frame, area, state, app.input_keys, theme)
        }
        Overlay::Changes(state) => {
            render_changes(frame, area, state, theme)
        }
        Overlay::RunInputs(state) => {
            render_run_inputs(frame, area, state, theme)
        }
        Overlay::Snapshots(state) => {
            render_snapshots(frame, area, state, theme)
        }
        Overlay::Restore(state) => {
            render_restore(frame, area, state, theme)
        }
        Overlay::Goal(state) => render_goal(frame, area, state, app.input_keys, theme),
        Overlay::Todos(todos) => render_todos(frame, area, todos, theme),
        Overlay::Context => render_context(frame, area, app, theme),
        Overlay::ConfirmYolo => render_confirm(
            frame,
            area,
            tr("Enable full access?"),
            tr("Harnex may run tools without asking. Runtime denylist and path safety still apply."),
            tr("Enter/y enable | Esc/n back"),
            theme,
        ),
        Overlay::ConfirmExit => render_confirm(
            frame,
            area,
            tr("Exit this terminal?"),
            tr("Your draft is kept. Exiting stops runtimes started by this terminal and their tasks. Shared runtimes stay open."),
            tr("c cancel + exit | e/Enter exit | Esc back"),
            theme,
        ),
    }
    if !app.navigation.is_empty() {
        let hint = tr(" Esc back | Ctrl+P command home ");
        let width = (UnicodeWidthStr::width(hint) as u16).min(area.width.saturating_sub(4));
        frame.render_widget(
            Paragraph::new(truncate(hint, width as usize))
                .style(Style::default().fg(theme.accent).bg(theme.surface)),
            Rect::new(
                area.right().saturating_sub(width + 2),
                area.bottom().saturating_sub(1),
                width,
                1,
            ),
        );
    }
}

pub(super) fn overlay_block<'a>(title: &'a str, theme: Theme) -> Block<'a> {
    let title_color = if [
        tr("Approval required"),
        tr("Plan review"),
        tr("Confirm restore"),
        tr("Enable full access?"),
    ]
    .contains(&title)
    {
        theme.warning
    } else {
        theme.foreground
    };
    Block::default()
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(theme.border))
        .style(theme.surface_style())
        .title(Span::styled(
            format!(" {title} "),
            Style::default()
                .fg(title_color)
                .add_modifier(Modifier::BOLD),
        ))
}

pub(super) fn render_help(
    frame: &mut Frame<'_>,
    area: Rect,
    scroll: &super::super::scroll::TranscriptScroll,
    input_keys: InputKeys,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(tr("Keyboard"), theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    let rows = super::super::shortcuts::ROWS;
    let mut lines = vec![
        Line::styled(
            tr("Ctrl+X → Q: press Ctrl+X, release, then Q"),
            Style::default().fg(theme.foreground),
        ),
        Line::styled(
            tr("Ctrl+P opens all commands, including history and settings"),
            Style::default().fg(theme.secondary),
        ),
        Line::styled(tr(input_keys.label()), Style::default().fg(theme.accent)),
        Line::raw(""),
    ];
    if cfg!(target_os = "macos") {
        lines.push(Line::styled(
            tr("Mac: Ctrl means Control; function keys may need Fn"),
            Style::default().fg(theme.secondary),
        ));
        lines.push(Line::styled(
            tr("Modified Enter needs terminal support; Ctrl+X → E opens an editor"),
            Style::default().fg(theme.secondary),
        ));
        lines.push(Line::raw(""));
    }
    lines.extend(
        rows.into_iter()
            .map(|(key, label)| {
                let label = tr(label);
                Line::from(vec![
                    Span::styled(format!("{key:<23} "), Style::default().fg(theme.accent)),
                    Span::styled(label, Style::default().fg(theme.foreground)),
                ])
            })
            .collect::<Vec<_>>(),
    );
    let body = Rect {
        height: inner.height.saturating_sub(1),
        ..inner
    };
    render_scrolled_lines(frame, body, lines, scroll);
    frame.render_widget(
        Paragraph::new(tr("Up/Down scroll | PgUp/PgDn page | Esc back")),
        Rect::new(inner.x, inner.bottom().saturating_sub(1), inner.width, 1),
    );
}

pub(super) fn render_text_view(
    frame: &mut Frame<'_>,
    area: Rect,
    state: &super::super::app::TextView,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(&state.title, theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 1,
        vertical: 0,
    });
    frame.render_widget(block, area);
    let body = Rect {
        height: inner.height.saturating_sub(2),
        ..inner
    };
    let lines = state
        .text
        .split('\n')
        .map(|line| Line::styled(line, Style::default().fg(theme.foreground)))
        .collect();
    render_scrolled_lines(frame, body, lines, &state.scroll);
    let hint = if state.draft {
        tr("PgUp/PgDn scroll | c copy | e edit | Esc back")
    } else {
        tr("PgUp/PgDn scroll | c copy | Esc back")
    };
    frame.render_widget(
        Paragraph::new(truncate(hint, inner.width as usize))
            .style(Style::default().fg(theme.muted)),
        Rect::new(inner.x, inner.bottom().saturating_sub(1), inner.width, 1),
    );
}

pub(super) fn render_confirm(
    frame: &mut Frame<'_>,
    area: Rect,
    title: &str,
    body: &str,
    actions: &str,
    theme: Theme,
) {
    frame.render_widget(Clear, area);
    let block = overlay_block(title, theme);
    let inner = block.inner(area).inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    frame.render_widget(block, area);
    frame.render_widget(
        Paragraph::new(vec![
            Line::styled(body.to_string(), Style::default().fg(theme.foreground)),
            Line::raw(""),
            Line::styled(actions.to_string(), Style::default().fg(theme.accent)),
        ])
        .wrap(Wrap { trim: true }),
        inner,
    );
}
