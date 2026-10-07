package com.chatapp.android.data;

import com.chatapp.android.model.Models;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Scans cached ciphertext first and then the authorized server pages without touching timeline state. */
public final class ConversationHistorySearch {
    public interface Source {
        boolean remoteAvailable();
        void cachedBefore(long beforeSequence, ChatRepository.Callback<ChatRepository.HistoryPage> callback);
        void latest(ChatRepository.Callback<ChatRepository.HistoryPage> callback);
        void before(long beforeSequence, ChatRepository.Callback<ChatRepository.HistoryPage> callback);
    }

    public interface Processor {
        void process(List<Models.WireMessage> page, String normalizedQuery, Callback callback);
    }

    public interface Callback {
        void onSuccess(ProcessedPage page);
        void onFailure(Exception failure);
    }

    public interface Listener {
        void onUpdate(Update update);
    }

    public static final class Match {
        public final Models.WireMessage message;
        public final String plaintext;

        public Match(Models.WireMessage message, String plaintext) {
            this.message = message;
            this.plaintext = plaintext == null ? "" : plaintext;
        }
    }

    public static final class ProcessedPage {
        public final List<Match> matches;
        public final int unreadableMessages;

        public ProcessedPage(List<Match> matches, int unreadableMessages) {
            this.matches = matches == null ? List.of() : List.copyOf(matches);
            this.unreadableMessages = Math.max(0, unreadableMessages);
        }
    }

    public static final class Update {
        public final List<Match> matches;
        public final long scannedMessages;
        public final boolean loading;
        public final boolean complete;
        public final boolean partial;
        public final int unreadableMessages;

        private Update(List<Match> matches, long scannedMessages, boolean loading,
                boolean complete, boolean partial, int unreadableMessages) {
            this.matches = List.copyOf(matches);
            this.scannedMessages = scannedMessages;
            this.loading = loading;
            this.complete = complete;
            this.partial = partial;
            this.unreadableMessages = unreadableMessages;
        }
    }

    private final Source source;
    private final Processor processor;
    private final Listener listener;
    private final String normalizedQuery;
    private final Set<UUID> seenIds = new HashSet<>();
    private final Set<Long> seenSequences = new HashSet<>();
    private final TreeMap<Long, Match> matchesBySequence = new TreeMap<>(Comparator.reverseOrder());
    private final Set<UUID> matchedIds = new HashSet<>();
    private long scannedMessages;
    private int unreadableMessages;
    private boolean cacheComplete;
    private boolean scanFailed;
    private boolean cancelled;
    private boolean finished;
    private long lastLocalSequence = Long.MAX_VALUE;
    private long localHighWaterSequence;

    public ConversationHistorySearch(String query, Source source, Processor processor, Listener listener) {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("query is required.");
        if (source == null || processor == null || listener == null) {
            throw new IllegalArgumentException("Search collaborators are required.");
        }
        this.normalizedQuery = normalize(query);
        this.source = source;
        this.processor = processor;
        this.listener = listener;
    }

    public void start() {
        if (finished || cancelled) return;
        emit(true, false, false);
        scanCachedPage();
    }

    public void cancel() {
        cancelled = true;
    }

    public static String normalize(String value) {
        if (value == null) return "";
        String canonical = Normalizer.normalize(value, Normalizer.Form.NFC);
        return Normalizer.normalize(canonical.toLowerCase(Locale.ROOT), Normalizer.Form.NFC).trim();
    }

    /** Matches a normalized query as a whole word or exact phrase, never as a substring. */
    public static boolean containsWholeNormalizedQuery(String value, String normalizedQuery) {
        String normalizedValue = normalize(value);
        String query = normalizedQuery == null ? "" : normalizedQuery.trim();
        if (query.isEmpty()) return false;

        int fromIndex = 0;
        while (fromIndex < normalizedValue.length()) {
            int matchStart = normalizedValue.indexOf(query, fromIndex);
            if (matchStart < 0) return false;
            int matchEnd = matchStart + query.length();
            int before = matchStart == 0 ? -1 : normalizedValue.codePointBefore(matchStart);
            int after = matchEnd >= normalizedValue.length()
                    ? -1 : normalizedValue.codePointAt(matchEnd);
            if (!isSearchWordCharacter(before) && !isSearchWordCharacter(after)) return true;

            int matchedCodePoint = normalizedValue.codePointAt(matchStart);
            fromIndex = matchStart + Character.charCount(matchedCodePoint);
        }
        return false;
    }

    private static boolean isSearchWordCharacter(int codePoint) {
        if (codePoint < 0) return false;
        int type = Character.getType(codePoint);
        return Character.isLetterOrDigit(codePoint) || codePoint == '_'
                || type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    private void scanCachedPage() {
        if (isStopped()) return;
        source.cachedBefore(lastLocalSequence, new ChatRepository.Callback<>() {
            @Override public void onSuccess(ChatRepository.HistoryPage page) {
                if (isStopped()) return;
                ChatRepository.HistoryPage safePage = page == null
                        ? new ChatRepository.HistoryPage(List.of(), false, false, true, null) : page;
                cacheComplete = safePage.historyComplete;
                List<Models.WireMessage> unique = uniqueMessages(safePage.messages);
                if (unique.isEmpty()) {
                    finishCacheScan();
                    return;
                }
                for (Models.WireMessage message : unique) {
                    localHighWaterSequence = Math.max(localHighWaterSequence, message.sequenceNumber);
                }
                lastLocalSequence = minimumSequence(unique);
                processPage(unique, () -> {
                    if (unique.size() < SyncCoordinator.HISTORY_PAGE_SIZE) finishCacheScan();
                    else scanCachedPage();
                });
            }

            @Override public void onFailure(Exception failure) {
                if (isStopped()) return;
                scanFailed = true;
                finishCacheScan();
            }
        });
    }

    private void finishCacheScan() {
        if (isStopped()) return;
        if (!source.remoteAvailable()) {
            finish(!cacheComplete || unreadableMessages > 0 || scanFailed);
            return;
        }
        source.latest(new ChatRepository.Callback<>() {
            @Override public void onSuccess(ChatRepository.HistoryPage page) {
                if (isStopped()) return;
                scanRemotePage(page);
            }

            @Override public void onFailure(Exception failure) {
                if (isStopped()) return;
                scanFailed = true;
                finish(true);
            }
        });
    }

    private void scanRemotePage(ChatRepository.HistoryPage page) {
        if (isStopped()) return;
        ChatRepository.HistoryPage safePage = page == null
                ? new ChatRepository.HistoryPage(List.of(), false, false, false, null) : page;
        boolean overlapsCachedHistory = cacheComplete && localHighWaterSequence > 0
                && safePage.messages.stream().anyMatch(message -> message != null
                        && message.sequenceNumber <= localHighWaterSequence && seenIds.contains(message.id));
        List<Models.WireMessage> unique = uniqueMessages(safePage.messages);
        if (safePage.messages.isEmpty()) {
            finish(unreadableMessages > 0 || safePage.refreshFailure != null);
            return;
        }
        long before = minimumSequence(safePage.messages);
        processPage(unique, () -> {
            if (isStopped()) return;
            if (safePage.refreshFailure != null || safePage.fromCache) {
                scanFailed = true;
                finish(true);
                return;
            }
            if (overlapsCachedHistory) {
                finish(unreadableMessages > 0);
                return;
            }
            if (!safePage.hasMore || before < 1) {
                finish(unreadableMessages > 0);
                return;
            }
            source.before(before, new ChatRepository.Callback<>() {
                @Override public void onSuccess(ChatRepository.HistoryPage next) {
                    if (isStopped()) return;
                    if (next == null || next.messages.isEmpty()) {
                        finish(unreadableMessages > 0);
                    } else {
                        scanRemotePage(next);
                    }
                }

                @Override public void onFailure(Exception failure) {
                    if (isStopped()) return;
                    scanFailed = true;
                    finish(true);
                }
            });
        });
    }

    private void processPage(List<Models.WireMessage> page, Runnable done) {
        if (isStopped()) return;
        if (page.isEmpty()) {
            done.run();
            return;
        }
        scannedMessages += page.size();
        emit(true, false, false);
        processor.process(page, normalizedQuery, new Callback() {
            @Override public void onSuccess(ProcessedPage processed) {
                if (isStopped()) return;
                if (processed != null) {
                    unreadableMessages += processed.unreadableMessages;
                    for (Match match : processed.matches) addMatch(match);
                }
                emit(true, false, false);
                done.run();
            }

            @Override public void onFailure(Exception failure) {
                if (isStopped()) return;
                unreadableMessages += page.size();
                emit(true, false, false);
                done.run();
            }
        });
    }

    private List<Models.WireMessage> uniqueMessages(List<Models.WireMessage> page) {
        ArrayList<Models.WireMessage> unique = new ArrayList<>();
        if (page == null) return unique;
        for (Models.WireMessage message : page) {
            if (message == null || message.id == null) continue;
            if (seenIds.add(message.id) && seenSequences.add(message.sequenceNumber)) unique.add(message);
        }
        return unique;
    }

    private void addMatch(Match match) {
        if (match == null || match.message == null) return;
        if (!matchedIds.add(match.message.id) || matchesBySequence.containsKey(match.message.sequenceNumber)) return;
        matchesBySequence.put(match.message.sequenceNumber, match);
    }

    private static long minimumSequence(List<Models.WireMessage> messages) {
        long minimum = Long.MAX_VALUE;
        for (Models.WireMessage message : messages) {
            if (message != null) minimum = Math.min(minimum, message.sequenceNumber);
        }
        return minimum == Long.MAX_VALUE ? 0 : minimum;
    }

    private boolean isStopped() {
        return cancelled || finished;
    }

    private void finish(boolean partial) {
        if (isStopped()) return;
        finished = true;
        emit(false, true, partial || unreadableMessages > 0 || scanFailed);
    }

    private void emit(boolean loading, boolean complete, boolean partial) {
        if (cancelled) return;
        listener.onUpdate(new Update(new ArrayList<>(matchesBySequence.values()), scannedMessages,
                loading, complete, partial, unreadableMessages));
    }
}
