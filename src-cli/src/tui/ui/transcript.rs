use super::*;

pub(super) fn render_transcript(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    let inner = area.inner(Margin {
        horizontal: 2,
        vertical: 1,
    });
    if inner.width == 0 || inner.height == 0 {
        return;
    }
    if app.timeline.is_empty() {
        app.scroll.position(0, inner.height, inner.width);
        render_empty(frame, inner, app, theme);
        return;
    }

    let mut lines = Vec::new();
    for item in &app.timeline {
        if item.kind == TimelineKind::User && !lines.is_empty() {
            lines.push(Line::raw(""));
        }
        if item.kind == TimelineKind::Thinking && !app.show_thinking {
            lines.push(Line::styled(
                tr("  Thinking collapsed | Ctrl+O details"),
                Style::default().fg(theme.muted),
            ));
            continue;
        }
        append_timeline_item(&mut lines, item, theme, inner.width);
        lines.push(Line::raw(""));
    }
    render_scrolled_lines(frame, inner, lines, &app.scroll);
}

pub(super) fn render_scrolled_lines(
    frame: &mut Frame<'_>,
    inner: Rect,
    lines: Vec<Line<'_>>,
    scroll: &super::super::scroll::TranscriptScroll,
) {
    // Paragraph's u16 scroll offset cannot address a long tool transcript.
    // Slice the physical rows first, then render only the requested viewport.
    let rows = lines
        .iter()
        .map(|line| {
            if line.width() <= inner.width as usize {
                1
            } else {
                Paragraph::new(line.clone())
                    .wrap(Wrap { trim: false })
                    .line_count(inner.width)
            }
        })
        .collect::<Vec<_>>();
    let top = scroll.position(rows.iter().sum(), inner.height, inner.width);
    let mut skipped = 0;
    let mut start = 0;
    while start < rows.len() && skipped + rows[start] <= top {
        skipped += rows[start];
        start += 1;
    }
    let within = top - skipped;
    let mut visible_rows = 0;
    let mut end = start;
    while end < rows.len() && visible_rows < within + inner.height as usize {
        visible_rows += rows[end];
        end += 1;
    }
    let visible = lines
        .into_iter()
        .skip(start)
        .take(end - start)
        .collect::<Vec<_>>();
    frame.render_widget(
        Paragraph::new(Text::from(visible))
            .wrap(Wrap { trim: false })
            .scroll((within.min(u16::MAX as usize) as u16, 0)),
        inner,
    );
}

pub(super) fn render_empty(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    let top = area.y + area.height.saturating_sub(10) / 3;
    let empty = Rect::new(
        area.x,
        top,
        area.width,
        area.height.saturating_sub(top - area.y),
    );
    let readiness = if !app.agent_available {
        tr("Ready for a conversation")
    } else if app.attached {
        tr("Connected to your workspace")
    } else {
        tr("Ready in your workspace")
    };
    let lines = vec![
        Line::styled(
            "Harnex",
            Style::default()
                .fg(theme.foreground)
                .add_modifier(Modifier::BOLD),
        ),
        Line::styled(
            if app.agent_available {
                tr("Project Agent")
            } else {
                tr("Personal conversations")
            },
            Style::default().fg(theme.foreground),
        ),
        Line::styled(readiness, Style::default().fg(theme.secondary)),
        Line::raw(""),
        Line::styled(
            tr("Ctrl+P command menu | F1 shortcuts"),
            Style::default()
                .fg(theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
        Line::styled(
            tr("History | Models & effort | Settings"),
            Style::default().fg(theme.secondary),
        ),
        Line::styled(
            tr("F2 model | F3 effort | Ctrl+N new"),
            Style::default().fg(theme.foreground),
        ),
        Line::styled(
            if app.agent_available {
                tr("Shift+Tab approval mode")
            } else {
                tr("Ask a question, write, or describe an image")
            },
            Style::default().fg(theme.secondary),
        ),
        Line::styled(
            tr("Ctrl+X → Q exit | press in sequence"),
            Style::default().fg(theme.muted),
        ),
    ];
    frame.render_widget(
        Paragraph::new(lines)
            .style(theme.base_style())
            .alignment(Alignment::Center),
        empty,
    );
}

pub(super) fn append_timeline_item(
    lines: &mut Vec<Line<'static>>,
    item: &TimelineItem,
    theme: Theme,
    width: u16,
) {
    let first_line = lines.len();
    match item.kind {
        TimelineKind::User => {
            let title = item
                .title
                .strip_prefix("You | ")
                .map(|channel| tf!("You | {channel}", "你 | {channel}"))
                .unwrap_or_else(|| tr(&item.title).to_string());
            lines.push(
                Line::from(vec![
                    Span::styled("│ ", Style::default().fg(theme.accent)),
                    Span::styled(
                        title,
                        Style::default()
                            .fg(theme.accent)
                            .add_modifier(Modifier::BOLD),
                    ),
                ])
                .style(Style::default().bg(theme.user_background)),
            );
            append_content(lines, &item.content, theme, width, "│ ", true);
            lines.push(Line::styled(
                "│ ",
                Style::default().fg(theme.accent).bg(theme.user_background),
            ));
        }
        TimelineKind::Assistant => {
            lines.push(Line::from(vec![
                Span::styled(
                    "  Harnex",
                    Style::default()
                        .fg(theme.foreground)
                        .add_modifier(Modifier::BOLD),
                ),
                Span::styled(
                    if item.running {
                        tr("  replying...")
                    } else {
                        ""
                    },
                    Style::default().fg(theme.secondary),
                ),
            ]));
            append_content(lines, &item.content, theme, width, "  ", false);
        }
        TimelineKind::Thinking => {
            lines.push(Line::styled(
                format!("  {}", tr("Thinking")),
                Style::default().fg(theme.secondary),
            ));
            append_content(lines, &item.content, theme, width, "  ", false);
        }
        TimelineKind::Tool => {
            let (status, color) = if item.queued {
                ("QUEUED", theme.secondary)
            } else if item.running {
                ("RUNNING", theme.accent)
            } else if item.failed {
                ("FAILED", theme.danger)
            } else {
                ("COMPLETED", theme.success)
            };
            let label = format!("{} | ", tr("Tool"));
            let status = format!("  [{}]", tr(status));
            let title_width = (width as usize).saturating_sub(
                5 + UnicodeWidthStr::width(label.as_str())
                    + UnicodeWidthStr::width(status.as_str()),
            );
            lines.push(Line::from(vec![
                Span::styled("  ── ", Style::default().fg(theme.border)),
                Span::styled(label, Style::default().fg(theme.secondary)),
                Span::styled(
                    truncate(&item.title, title_width),
                    Style::default()
                        .fg(theme.foreground)
                        .add_modifier(Modifier::BOLD),
                ),
                Span::styled(status, Style::default().fg(color)),
            ]));
            if let Some(purpose) = &item.purpose {
                append_content(lines, purpose, theme, width, "    ", false);
            }
            if let Some((label, input)) = &item.tool_input {
                append_content(
                    lines,
                    input,
                    theme,
                    width,
                    &format!("    {}: ", tr(label)),
                    false,
                );
            }
            if !item.content.is_empty() {
                lines.push(Line::styled(
                    format!("    │ {}", tr("Output")),
                    Style::default().fg(theme.secondary),
                ));
                let mut output = Vec::new();
                append_content(
                    &mut output,
                    &item.content,
                    theme,
                    width.saturating_sub(6),
                    "",
                    false,
                );
                for mut line in output {
                    line.spans
                        .insert(0, Span::styled("    │ ", Style::default().fg(theme.border)));
                    lines.push(line);
                }
            }
        }
        TimelineKind::Notice | TimelineKind::Warning | TimelineKind::Error => {
            let (symbol, color) = match item.kind {
                TimelineKind::Notice => ("-", theme.secondary),
                TimelineKind::Warning => ("!", theme.warning),
                _ => ("x", theme.danger),
            };
            lines.push(Line::from(vec![
                Span::styled(format!("  {symbol} "), Style::default().fg(color)),
                Span::styled(
                    tr(&item.title).to_string(),
                    Style::default().fg(color).add_modifier(Modifier::BOLD),
                ),
            ]));
            append_content(lines, tr(&item.content), theme, width, "    ", false);
        }
    }
    if item.kind == TimelineKind::User {
        for line in &mut lines[first_line..] {
            *line = filled_line(
                line.clone(),
                width,
                Style::default().bg(theme.user_background),
            );
        }
    }
}

pub(super) fn append_content(
    lines: &mut Vec<Line<'static>>,
    content: &str,
    theme: Theme,
    width: u16,
    indent: &str,
    user: bool,
) {
    let mut in_code = false;
    for source in content.lines() {
        if source.trim_start().starts_with("```") {
            in_code = !in_code;
            continue;
        }
        let (prefix, raw, style) = if in_code {
            (
                indent.to_string(),
                source.to_string(),
                Style::default().fg(theme.foreground).bg(if user {
                    theme.user_background
                } else {
                    theme.inset
                }),
            )
        } else if let Some(heading) = source
            .strip_prefix("### ")
            .or_else(|| source.strip_prefix("## "))
            .or_else(|| source.strip_prefix("# "))
        {
            (
                indent.to_string(),
                heading.to_string(),
                Style::default()
                    .fg(theme.foreground)
                    .add_modifier(Modifier::BOLD),
            )
        } else if let Some(item) = source.strip_prefix("- ") {
            (
                format!("{indent}- "),
                item.to_string(),
                Style::default().fg(theme.foreground),
            )
        } else {
            (
                indent.to_string(),
                source.to_string(),
                Style::default().fg(theme.foreground),
            )
        };
        let wrap_width = (width as usize)
            .saturating_sub(UnicodeWidthStr::width(prefix.as_str()))
            .max(1);
        let wrapped = textwrap::wrap(&raw, wrap_width);
        if wrapped.is_empty() {
            lines.push(Line::raw(prefix));
            continue;
        }
        for (index, part) in wrapped.into_iter().enumerate() {
            let prefix = if index == 0 || user {
                prefix.clone()
            } else {
                " ".repeat(UnicodeWidthStr::width(prefix.as_str()))
            };
            let mut line = Line::from(vec![
                Span::styled(
                    prefix,
                    Style::default().fg(if user { theme.accent } else { theme.foreground }),
                ),
                Span::styled(part.into_owned(), style),
            ]);
            if user || in_code {
                line = filled_line(
                    line,
                    width,
                    Style::default().bg(if user {
                        theme.user_background
                    } else {
                        theme.inset
                    }),
                );
            }
            lines.push(line);
        }
    }
}

pub(super) fn filled_line(mut line: Line<'static>, width: u16, style: Style) -> Line<'static> {
    let padding = " ".repeat((width as usize).saturating_sub(line.width()));
    line.spans.push(Span::styled(padding, style));
    line.style = line.style.patch(style);
    line
}
