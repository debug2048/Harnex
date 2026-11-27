use super::*;

pub(super) fn render_header(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    let title = if area.width < 90 {
        truncate(&app.workspace.name, 24)
    } else {
        truncate(
            &format!("{} | {}", app.workspace.name, app.thread_label()),
            54,
        )
    };
    let status_style = task_status_style(app.run_status(), theme);
    let metadata = format!(
        "{} | {} | ",
        if app.agent_available {
            tr(&app.permission_mode)
        } else {
            tr("Conversation")
        },
        truncate(&app.actual_model(), if area.width < 90 { 16 } else { 24 }),
    );
    let status = tr(app.run_status());
    let git_label = if app.agent_available {
        app.workspace_git.label()
    } else {
        None
    };
    let title_budget = (area.width as usize).saturating_sub(
        10 + UnicodeWidthStr::width(metadata.as_str()) + UnicodeWidthStr::width(status),
    );
    let branch = if area.width >= 90 {
        git_label
            .as_ref()
            .map(|label| {
                format!(
                    " | git: {}",
                    truncate(label, (title_budget.saturating_sub(8) / 2).min(32))
                )
            })
            .unwrap_or_default()
    } else {
        String::new()
    };
    let title = truncate(
        &title,
        title_budget.saturating_sub(UnicodeWidthStr::width(branch.as_str())),
    );
    let used = 8
        + UnicodeWidthStr::width(title.as_str())
        + UnicodeWidthStr::width(branch.as_str())
        + UnicodeWidthStr::width(metadata.as_str())
        + UnicodeWidthStr::width(status);
    let gap = " ".repeat((area.width as usize).saturating_sub(used).max(1));
    let line = Line::from(vec![
        Span::styled(
            " harnex ",
            Style::default()
                .fg(theme.foreground)
                .add_modifier(Modifier::BOLD),
        ),
        Span::styled(title, Style::default().fg(theme.foreground)),
        Span::styled(branch, Style::default().fg(theme.muted)),
        Span::raw(gap),
        Span::styled(metadata, Style::default().fg(theme.muted)),
        Span::styled(status, status_style),
        Span::raw(" "),
    ]);
    let mut lines = vec![line];
    // The header already reserves two rows; use its spare row in narrow terminals.
    if area.width < 90 {
        if let Some(label) = git_label {
            lines.push(Line::styled(
                format!(
                    " git: {}",
                    truncate(&label, area.width.saturating_sub(7) as usize)
                ),
                Style::default().fg(theme.muted),
            ));
        }
    }
    frame.render_widget(Paragraph::new(lines), area);
}

pub(super) fn render_footer(frame: &mut Frame<'_>, area: Rect, app: &App, theme: Theme) {
    // Never write the physical last column: some Windows hosts wrap it immediately.
    let area = Rect {
        width: area.width.saturating_sub(1),
        ..area
    };
    let help = if area.width >= 40 {
        tr("F1 shortcuts")
    } else {
        "F1"
    };
    let help_width = (UnicodeWidthStr::width(help) as u16 + 2).min(area.width);
    let help_area = Rect::new(
        area.right().saturating_sub(help_width),
        area.y,
        help_width,
        area.height,
    );
    frame.render_widget(
        Paragraph::new(help)
            .alignment(Alignment::Right)
            .style(Style::default().fg(theme.accent)),
        help_area,
    );
    let area = Rect {
        width: area.width.saturating_sub(help_width + 1),
        ..area
    };
    let budget = area.width.saturating_sub(2) as usize;
    let text = if app.leader.is_some() {
        format!(
            " {}",
            truncate(
                tr("Release Ctrl+X, then: Q exit | M model | R effort | Esc cancel"),
                budget
            )
        )
    } else if let Some((notice, _)) = app.notice.as_ref() {
        format!(" {}", truncate(tr(notice), budget))
    } else if app.overlay.is_none() && !app.scroll.is_following() {
        let hint = if app.unread > 0 {
            tf!(
                "Reading history | {} new | Ctrl+End latest",
                "回看记录 | {} 条新消息 | Ctrl+End 最新",
                app.unread
            )
        } else {
            tr("Reading history | PgUp/PgDn | Ctrl+End latest").into()
        };
        format!(" {}", truncate(&hint, budget))
    } else if app.overlay.is_some() {
        format!(
            " {}",
            truncate(tr("Esc back | Ctrl+P command home"), budget)
        )
    } else {
        let live = app.live_run_id().is_some();
        let mut left = tr(app.input_keys.footer_hint(live));
        let compact_right = tr("ctrl+p commands");
        let mut right = if app.unread > 0 {
            tf!(
                "{} new | pgdn follow",
                "{} 条新消息 | pgdn 跟随",
                app.unread
            )
        } else if app.can_switch_scope {
            tf!(
                "f6 {} | ctrl+p commands",
                "f6 {} | ctrl+p 命令",
                if app.agent_available {
                    tr("conversation")
                } else {
                    tr("agent")
                }
            )
        } else {
            compact_right.to_string()
        };
        if UnicodeWidthStr::width(left) + UnicodeWidthStr::width(right.as_str()) + 2 > budget {
            right = compact_right.to_string();
        }
        if UnicodeWidthStr::width(left) + UnicodeWidthStr::width(right.as_str()) + 2 > budget {
            right.clear();
        }
        if UnicodeWidthStr::width(left) > budget {
            left = tr(app.input_keys.compact_hint());
        }
        if UnicodeWidthStr::width(left) > budget {
            left = tr(app.input_keys.minimal_hint());
        }
        if UnicodeWidthStr::width(left) > budget {
            left = "";
        }
        if UnicodeWidthStr::width(right.as_str()) > budget {
            right = "Ctrl+P".to_string();
        }
        let right = truncate(&right, budget);
        let gap =
            " ".repeat(budget.saturating_sub(
                UnicodeWidthStr::width(left) + UnicodeWidthStr::width(right.as_str()),
            ));
        format!(" {left}{gap}{right}")
    };
    frame.render_widget(
        Paragraph::new(text).style(Style::default().fg(theme.muted)),
        area,
    );
}
