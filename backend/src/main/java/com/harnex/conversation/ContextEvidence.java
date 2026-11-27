package com.harnex.conversation;

import com.harnex.model.ContextFragment;
import com.harnex.model.HistoryReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Exact source text already present in a request. A source locator on a lossy summary is attribution,
 * not proof that the original message was shown. Callers therefore add only text they actually render.
 */
public final class ContextEvidence {
    private ContextEvidence() {}

    private record Key(String scopeId, String conversationId, String messageId, String executionRecordId, long revision) {}

    public static ContextFragment source(String scopeId, String conversationId, MessageRecord source) {
        return new ContextFragment(scopeId, new HistoryReference(conversationId, source.messageId(), null, source.revision()),
            source.plainText(), true);
    }

    /** Request-local only. Insertion order is stable; evidence collection never reorders model messages. */
    public static final class Collector {
        private final Map<Key, List<ContextFragment>> visible = new LinkedHashMap<>();

        public Collector() {}
        public Collector(List<ContextFragment> fragments) { addAll(fragments); }

        public boolean covers(ContextFragment fragment) {
            Key key = key(fragment);
            if (key == null) return false;
            for (ContextFragment prior : visible.getOrDefault(key, List.of())) {
                // Completeness never licenses dropping unseen text. Even partial fragments can safely
                // cover a smaller exact quote, but only when that entire quote was actually displayed.
                if (prior.text().contains(fragment.text())) return true;
            }
            return false;
        }

        public void add(ContextFragment fragment) {
            Key key = key(fragment);
            if (key == null || covers(fragment)) return;
            visible.computeIfAbsent(key, ignored -> new ArrayList<>()).add(fragment);
        }

        public void addAll(List<ContextFragment> fragments) {
            if (fragments != null) fragments.forEach(this::add);
        }

        public List<ContextFragment> uncovered(List<ContextFragment> fragments) {
            return fragments == null ? List.of() : fragments.stream().filter(Objects::nonNull).filter(f -> !covers(f)).toList();
        }

        public List<ContextFragment> fragments() {
            return visible.values().stream().flatMap(List::stream).toList();
        }

        private static Key key(ContextFragment fragment) {
            if (fragment == null || fragment.scopeId() == null || fragment.source() == null || fragment.text() == null
                || fragment.text().isBlank()) return null;
            HistoryReference source = fragment.source();
            if (source.conversationId() == null || source.revision() < 1
                || (source.messageId() == null) == (source.executionRecordId() == null)) return null;
            return new Key(fragment.scopeId(), source.conversationId(), source.messageId(), source.executionRecordId(), source.revision());
        }
    }
}
