package com.dac.threatdetector.core.ai;

import com.dac.threatdetector.core.ai.AiConfig.Config;
import com.dac.threatdetector.core.ai.AiConfig.ProviderConfig;
import com.dac.threatdetector.core.ai.AiParser.ParsedOverview;
import com.dac.threatdetector.core.ai.AiProviders.AttemptError;
import com.dac.threatdetector.core.ai.AiProviders.AttemptException;
import com.dac.threatdetector.core.ai.AiTransport.HttpTransport;
import com.dac.threatdetector.core.ai.AiTypes.AiErrorException;
import com.dac.threatdetector.core.ai.AiTypes.AiStatus;
import com.dac.threatdetector.core.ai.AiTypes.ModelList;
import com.dac.threatdetector.core.ai.AiTypes.Overview;
import com.dac.threatdetector.core.ai.AiTypes.OverviewRequest;
import com.dac.threatdetector.core.ai.AiTypes.ProviderStatus;
import com.dac.threatdetector.core.ai.AiTypes.SettingsPatch;
import com.dac.threatdetector.core.ai.AiTypes.TestResult;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

/** Orchestration: settings, failover, cooldowns, daily caps, model discovery, spacing, cache. */
public final class AiService {
    private static final int CACHE_MAX = 100;

    public record Limits(
            Duration attemptTimeout,
            Duration totalBudget,
            Duration spacing,
            int dailyCap,
            int maxProviders,
            long cooldownBaseSecs,
            long cooldownMaxSecs) {
        public static Limits defaults() {
            return new Limits(
                    Duration.ofSeconds(8),
                    Duration.ofSeconds(15),
                    Duration.ofSeconds(4),
                    100,
                    2,
                    30,
                    300);
        }
    }

    interface Clock {
        Instant now();
        long nowEpochMillis();
        long epochDay();
        int jitterNanos();
    }

    private static final class SystemClock implements Clock {
        @Override public Instant now() { return Instant.now(); }
        @Override public long nowEpochMillis() { return System.currentTimeMillis(); }
        @Override public long epochDay() { return java.time.Instant.now().getEpochSecond() / 86_400; }
        @Override public int jitterNanos() { return ThreadLocalRandom.current().nextInt(1_000_000_000); }
    }

    private static final class CacheEntry {
        final long key;
        final Overview overview;
        CacheEntry(long key, Overview overview) { this.key = key; this.overview = overview; }
    }

    private static final class Inner {
        Config config;
        final Set<String> invalid = new HashSet<>();
        final Map<String, Instant> cooldownUntil = new HashMap<>();
        final Map<String, Long> cooldownSecs = new HashMap<>();
        long day;
        final Map<String, Integer> counts = new HashMap<>();
        final Map<String, String> models = new HashMap<>();
        final Set<String> badModels = new HashSet<>();
        Instant lastAttempt;
        final ArrayDeque<CacheEntry> cache = new ArrayDeque<>();

        Inner(Config config, long day) { this.config = config; this.day = day; }
    }

    private enum SkipReasonKind { INVALID, CAPPED, COOLING }
    private record SkipReason(SkipReasonKind kind, Long seconds) {}

    private final HttpTransport transport;
    private final Path configPath;
    private final Limits limits;
    private final Clock clock;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final ReentrantLock callLock = new ReentrantLock();
    private final Inner inner;

    public AiService(HttpTransport transport, Path configPath) {
        this(transport, configPath, Limits.defaults(), new SystemClock());
    }

    AiService(HttpTransport transport, Path configPath, Limits limits, Clock clock) {
        this.transport = transport;
        this.configPath = configPath;
        this.limits = limits == null ? Limits.defaults() : limits;
        this.clock = clock == null ? new SystemClock() : clock;
        this.inner = new Inner(Config.load(configPath), this.clock.epochDay());
    }

    public AiStatus getStatus() {
        stateLock.lock();
        try {
            rollDay(inner);
            return buildStatus(inner, limits.dailyCap());
        } finally {
            stateLock.unlock();
        }
    }

    public AiStatus saveSettings(SettingsPatch patch) {
        SettingsPatch p = patch == null ? new SettingsPatch(null, null, null, null, null) : patch;
        stateLock.lock();
        try {
            if (p.consent() != null) {
                inner.config = new Config(p.consent(), inner.config.providers() == null ? new AiConfig.ProvidersConfig() : inner.config.providers());
            }
            if (p.provider() != null) {
                String provider = p.provider();
                AiConfig.ProvidersConfig providers = inner.config.providers() == null ? new AiConfig.ProvidersConfig() : inner.config.providers();
                ProviderConfig cfg = providers.get(provider);
                if (cfg == null) {
                    throw AiErrorException.of("BadResponse", "Unknown provider.");
                }
                if (p.apiKey() != null) {
                    String key = p.apiKey().trim();
                    cfg = cfg.withApiKey(key.isEmpty() ? null : key);
                    inner.invalid.remove(provider);
                    inner.cooldownUntil.remove(provider);
                    inner.cooldownSecs.remove(provider);
                    inner.models.remove(provider);
                    inner.badModels.remove(provider);
                    inner.cache.clear();
                }
                if (p.model() != null) {
                    String model = p.model().trim();
                    cfg = cfg.withModel(model.isEmpty() ? null : model);
                    inner.models.remove(provider);
                    inner.badModels.remove(provider);
                    inner.cache.clear();
                }
                if (p.baseUrl() != null) {
                    String base = trimTrailingSlashes(p.baseUrl().trim());
                    cfg = cfg.withBaseUrl(base.isEmpty() ? null : base);
                    inner.cache.clear();
                }
                inner.config = new Config(inner.config.consent(), providers.with(provider, cfg));
            }
            saveConfig(inner.config);
        } finally {
            stateLock.unlock();
        }
        return getStatus();
    }

    public void clearKey(String provider) {
        stateLock.lock();
        try {
            AiConfig.ProvidersConfig providers = inner.config.providers() == null ? new AiConfig.ProvidersConfig() : inner.config.providers();
            ProviderConfig cfg = providers.get(provider);
            if (cfg == null) throw AiErrorException.of("BadResponse", "Unknown provider.");
            cfg = cfg.withApiKey(null);
            inner.config = new Config(inner.config.consent(), providers.with(provider, cfg));
            inner.invalid.remove(provider);
            inner.cooldownUntil.remove(provider);
            inner.cooldownSecs.remove(provider);
            inner.models.remove(provider);
            inner.badModels.remove(provider);
            inner.cache.clear();
            saveConfig(inner.config);
        } finally {
            stateLock.unlock();
        }
    }

    public TestResult testConnection(String provider) {
        ProviderConfig cfg;
        stateLock.lock();
        try {
            AiConfig.ProvidersConfig providers = inner.config.providers();
            ProviderConfig found = providers == null ? null : providers.get(provider);
            if (found == null) return failedTest("Unknown provider.");
            cfg = found;
        } finally {
            stateLock.unlock();
        }
        if (!cfg.hasKey()) return failedTest("No key saved for this provider.");
        if (AiTypes.PROVIDER_CUSTOM.equals(provider) && AiProviders.baseUrl(provider, cfg).isEmpty()) {
            return failedTest("Set a base URL first.");
        }
        try {
            List<String> models = AiProviders.listModels(transport, provider, cfg, limits.attemptTimeout());
            List<String> usable = new ArrayList<>();
            for (String model : models) if (AiProviders.chatCapable(provider, model)) usable.add(model);
            String saved = cfg.model() == null ? null : cfg.model().trim();
            String model = "";
            if (saved != null && !saved.isEmpty()) {
                for (String u : usable) {
                    if (u.equals(saved)) { model = saved; break; }
                }
            }
            if (model.isEmpty()) model = AiProviders.pickModel(provider, usable).orElse(AiProviders.defaultModel(provider));
            if (model == null || model.isEmpty()) return failedTest("No usable model was found.");
            stateLock.lock();
            try {
                inner.models.put(staticProvider(provider), model);
            } finally {
                stateLock.unlock();
            }
            return new TestResult(true, "Key accepted.", model);
        } catch (AttemptException e) {
            AttemptError err = e.error();
            if (err instanceof AttemptError.Unauthorized) {
                stateLock.lock();
                try { inner.invalid.add(staticProvider(provider)); } finally { stateLock.unlock(); }
                return failedTest("The key was rejected by the provider.");
            }
            if (err instanceof AttemptError.RateLimited) return failedTest("The provider is busy. Try again later.");
            if (err instanceof AttemptError.Timeout || err instanceof AttemptError.Network) {
                return failedTest("Could not reach the provider.");
            }
            return failedTest("The provider did not answer correctly.");
        }
    }

    public ModelList listModelsFor(String provider) {
        ProviderConfig cfg;
        stateLock.lock();
        try {
            AiConfig.ProvidersConfig providers = inner.config.providers();
            ProviderConfig found = providers == null ? null : providers.get(provider);
            if (found == null) throw AiErrorException.of("BadResponse", "Unknown provider.");
            cfg = found;
        } finally {
            stateLock.unlock();
        }
        if (!cfg.hasKey()) throw AiErrorException.noKey();
        if (AiTypes.PROVIDER_CUSTOM.equals(provider) && AiProviders.baseUrl(provider, cfg).isEmpty()) {
            throw AiErrorException.of("BadResponse", "Set a base URL first.");
        }
        try {
            List<String> models = AiProviders.listModels(transport, provider, cfg, limits.attemptTimeout());
            List<String> usable = new ArrayList<>();
            for (String model : models) if (AiProviders.chatCapable(provider, model)) usable.add(model);
            if (usable.isEmpty()) throw AiErrorException.of("BadResponse", "No usable models were returned.");
            return new ModelList(List.copyOf(usable));
        } catch (AttemptException e) {
            AttemptError err = e.error();
            if (err instanceof AttemptError.Unauthorized) {
                stateLock.lock();
                try { inner.invalid.add(staticProvider(provider)); } finally { stateLock.unlock(); }
                throw AiErrorException.of("Unauthorized", "The key was rejected by the provider.");
            }
            if (err instanceof AttemptError.RateLimited rl) {
                Long secs = rl.retryAfterSeconds();
                throw AiErrorException.allFailed(secs == null ? 60L : secs);
            }
            if (err instanceof AttemptError.Timeout) {
                throw AiErrorException.of("Timeout", "The provider did not answer in time.");
            }
            if (err instanceof AttemptError.Network) {
                throw AiErrorException.of("Network", "Could not reach the provider.");
            }
            throw AiErrorException.allFailed(null);
        }
    }

    public Overview overview(OverviewRequest request) {
        if (request == null || request.scope() == null
                || (!"item".equals(request.scope()) && !"batch".equals(request.scope()))) {
            throw AiErrorException.of("BadResponse", "Unknown overview scope.");
        }
        JsonNode payload = request.payload();
        if (payload == null || !payload.isObject()) {
            throw AiErrorException.of("BadResponse", "Missing overview payload.");
        }
        long cacheKey = payloadHash(request.scope(), payload);

        List<Candidate> candidates;
        stateLock.lock();
        try {
            rollDay(inner);
            if (!inner.config.consent()) throw AiErrorException.consent();
            Config config = inner.config;
            boolean anyKey = false;
            List<SkipReason> states = new ArrayList<>();
            List<Candidate> available = new ArrayList<>();
            Instant now = clock.now();
            for (String id : AiTypes.PROVIDER_IDS) {
                ProviderConfig cfg = config.providers() == null ? null : config.providers().get(id);
                if (cfg == null || !cfg.hasKey()) continue;
                if (AiTypes.PROVIDER_CUSTOM.equals(id) && AiProviders.baseUrl(id, cfg).isEmpty()) continue;
                anyKey = true;
                if (inner.invalid.contains(id)) {
                    states.add(new SkipReason(SkipReasonKind.INVALID, null));
                    continue;
                }
                if (inner.counts.getOrDefault(id, 0) >= limits.dailyCap()) {
                    states.add(new SkipReason(SkipReasonKind.CAPPED, null));
                    continue;
                }
                Instant until = inner.cooldownUntil.get(id);
                if (until != null && until.isAfter(now)) {
                    long secs = Math.max(0, Duration.between(now, until).getSeconds()) + 1;
                    states.add(new SkipReason(SkipReasonKind.COOLING, secs));
                    continue;
                }
                available.add(new Candidate(id, cfg));
            }
            if (!anyKey) throw AiErrorException.noKey();
            Overview cached = cacheGet(inner, cacheKey);
            if (cached != null) return cached;
            if (available.isEmpty()) throw classifySkips(states);
            candidates = available;
        } finally {
            stateLock.unlock();
        }

        callLock.lock();
        try {
            Duration wait = null;
            stateLock.lock();
            try {
                if (inner.lastAttempt != null) {
                    Duration elapsed = Duration.between(inner.lastAttempt, clock.now());
                    if (elapsed.compareTo(limits.spacing()) < 0) {
                        wait = limits.spacing().minus(elapsed);
                    }
                }
            } finally {
                stateLock.unlock();
            }
            if (wait != null && !wait.isZero() && !wait.isNegative()) {
                sleepQuietly(wait);
            }

            String prompt = AiPrompt.buildUserPrompt(request.scope(), payload);
            String risk = textOf(payload, "riskLevel", "not_verified");
            String verdict = textOf(payload, "status", "not_verified");
            Instant deadline = clock.now().plus(limits.totalBudget());
            int attempted = 0;
            List<AttemptError> failures = new ArrayList<>();
            boolean budgetExhausted = false;

            for (Candidate candidate : candidates) {
                if (attempted >= limits.maxProviders() || !clock.now().isBefore(deadline)) {
                    budgetExhausted = !clock.now().isBefore(deadline);
                    break;
                }
                if (!providerAvailable(candidate.id())) continue;

                String model;
                try {
                    model = modelFor(candidate.id(), candidate.cfg());
                } catch (AttemptException e) {
                    if (e.error() instanceof AttemptError.Unauthorized) {
                        stateLock.lock();
                        try { inner.invalid.add(candidate.id()); } finally { stateLock.unlock(); }
                        failures.add(e.error());
                        attempted += 1;
                        continue;
                    }
                    failures.add(e.error());
                    attempted += 1;
                    continue;
                }

                if (!clock.now().isBefore(deadline)) break;
                stateLock.lock();
                try {
                    inner.counts.put(candidate.id(), inner.counts.getOrDefault(candidate.id(), 0) + 1);
                    inner.lastAttempt = clock.now();
                } finally {
                    stateLock.unlock();
                }

                boolean retried = false;
                boolean modelRetried = false;
                AttemptOutcome outcome;
                while (true) {
                    Duration remaining = Duration.between(clock.now(), deadline);
                    if (remaining.isZero() || remaining.isNegative()) {
                        budgetExhausted = true;
                        outcome = AttemptOutcome.err(new AttemptError.Timeout());
                        break;
                    }
                    Duration timeout = limits.attemptTimeout().compareTo(remaining) < 0 ? limits.attemptTimeout() : remaining;
                    try {
                        String text = AiProviders.chat(transport, candidate.id(), candidate.cfg(), model, prompt, timeout);
                        outcome = AttemptOutcome.ok(text);
                        break;
                    } catch (AttemptException e) {
                        AttemptError err = e.error();
                        if (err instanceof AttemptError.ModelNotFound && !modelRetried) {
                            modelRetried = true;
                            stateLock.lock();
                            try { inner.badModels.add(candidate.id()); } finally { stateLock.unlock(); }
                            try {
                                model = discoverModel(candidate.id(), candidate.cfg());
                                continue;
                            } catch (AttemptException discoverErr) {
                                outcome = AttemptOutcome.err(discoverErr.error());
                                break;
                            }
                        }
                        if (!retried && retryable(err) && clock.now().isBefore(deadline)) {
                            retried = true;
                            sleepQuietly(randomDelay());
                            continue;
                        }
                        outcome = AttemptOutcome.err(err);
                        break;
                    }
                }

                if (outcome.text != null) {
                    ParsedOverview parsed;
                    try {
                        parsed = AiParser.parseOverview(outcome.text);
                    } catch (AiErrorException parseErr) {
                        failures.add(new AttemptError.BadResponse());
                        attempted += 1;
                        continue;
                    }
                    AiParser.enforceConsistency(parsed, risk, verdict);
                    Overview overview = intoOverview(parsed, candidate.id(), model);
                    stateLock.lock();
                    try {
                        inner.cooldownSecs.remove(candidate.id());
                        inner.cooldownUntil.remove(candidate.id());
                        cachePut(inner, cacheKey, overview);
                    } finally {
                        stateLock.unlock();
                    }
                    return overview;
                } else {
                    attempted += 1;
                    recordFailure(candidate.id(), outcome.error);
                    failures.add(outcome.error);
                }
            }

            stateLock.lock();
            try {
                if (budgetExhausted) throw AiErrorException.allFailed(null);
                throw classifyFailures(failures, inner);
            } finally {
                stateLock.unlock();
            }
        } finally {
            callLock.unlock();
        }
    }

    private record Candidate(String id, ProviderConfig cfg) {}
    private static final class AttemptOutcome {
        final String text;
        final AttemptError error;
        private AttemptOutcome(String text, AttemptError error) { this.text = text; this.error = error; }
        static AttemptOutcome ok(String text) { return new AttemptOutcome(text, null); }
        static AttemptOutcome err(AttemptError error) { return new AttemptOutcome(null, error == null ? new AttemptError.BadResponse() : error); }
    }

    private boolean providerAvailable(String id) {
        stateLock.lock();
        try {
            rollDay(inner);
            if (inner.invalid.contains(id)) return false;
            if (inner.counts.getOrDefault(id, 0) >= limits.dailyCap()) return false;
            Instant until = inner.cooldownUntil.get(id);
            return until == null || !until.isAfter(clock.now());
        } finally {
            stateLock.unlock();
        }
    }

    private String modelFor(String id, ProviderConfig cfg) throws AttemptException {
        boolean overrideBad;
        String cached;
        stateLock.lock();
        try {
            overrideBad = inner.badModels.contains(id);
            cached = inner.models.get(id);
        } finally {
            stateLock.unlock();
        }
        if (!overrideBad) {
            String override = cfg == null || cfg.model() == null ? null : cfg.model().trim();
            if (override != null && !override.isEmpty()) return override;
        }
        if (cached != null && !cached.isEmpty()) return cached;
        return discoverModel(id, cfg);
    }

    private String discoverModel(String id, ProviderConfig cfg) throws AttemptException {
        try {
            List<String> models = AiProviders.listModels(transport, id, cfg, limits.attemptTimeout());
            List<String> usable = new ArrayList<>();
            for (String m : models) if (AiProviders.chatCapable(id, m)) usable.add(m);
            String chosen = AiProviders.pickModel(id, usable).orElse(null);
            if (chosen == null) {
                List<String> preferred = AiProviders.preferredModels(id);
                if (!preferred.isEmpty()) chosen = preferred.get(0);
            }
            if (chosen != null) {
                stateLock.lock();
                try { inner.models.put(id, chosen); } finally { stateLock.unlock(); }
                return chosen;
            }
            return fallbackModel(id);
        } catch (AttemptException e) {
            if (e.error() instanceof AttemptError.Unauthorized) throw e;
            return fallbackModel(id);
        }
    }

    private void recordFailure(String id, AttemptError err) {
        if (err instanceof AttemptError.Unauthorized) {
            stateLock.lock();
            try { inner.invalid.add(id); } finally { stateLock.unlock(); }
            return;
        }
        if (err instanceof AttemptError.RateLimited rl) {
            long secs = rl.retryAfterSeconds() == null ? 60L : Math.max(1L, rl.retryAfterSeconds());
            stateLock.lock();
            try { inner.cooldownUntil.put(id, clock.now().plusSeconds(secs)); } finally { stateLock.unlock(); }
            return;
        }
        if (err instanceof AttemptError.Overloaded) {
            stateLock.lock();
            try { bumpCooldown(inner, id, limits, clock.now()); } finally { stateLock.unlock(); }
        }
    }

    private void saveConfig(Config config) {
        try {
            config.save(configPath);
        } catch (IOException e) {
            throw AiErrorException.of("Disabled", "Could not save AI settings.");
        }
    }

    private void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(Math.max(0, duration.toMillis()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Duration randomDelay() {
        int nanos = Math.floorMod(clock.jitterNanos(), 1_000_000_000);
        long ms = 100L + (Integer.toUnsignedLong(nanos) % 200L);
        return Duration.ofMillis(ms);
    }

    static long payloadHash(String scope, JsonNode payload) {
        long hash = 0xcbf29ce484222325L;
        String body = payload == null ? "null" : payload.toString();
        byte[] scopeBytes = (scope == null ? "" : scope).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : scopeBytes) {
            hash ^= (b & 0xffL);
            hash *= 0x00000100000001b3L;
        }
        hash ^= 0L; // single 0x00 separator
        hash *= 0x00000100000001b3L;
        byte[] bodyBytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : bodyBytes) {
            hash ^= (b & 0xffL);
            hash *= 0x00000100000001b3L;
        }
        return hash;
    }

    static String trimTrailingSlashes(String s) {
        String out = s == null ? "" : s;
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static String textOf(JsonNode value, String key, String fallback) {
        if (value == null) return fallback;
        JsonNode node = value.get(key);
        if (node == null || !node.isTextual()) return fallback;
        return node.asText();
    }

    private static boolean retryable(AttemptError err) {
        return err instanceof AttemptError.Timeout
                || err instanceof AttemptError.Network
                || err instanceof AttemptError.Server;
    }

    private static String fallbackModel(String id) throws AttemptException {
        String model = AiProviders.defaultModel(id);
        if (model == null || model.isEmpty()) throw new AttemptException(new AttemptError.BadResponse());
        return model;
    }

    private static long bumpCooldown(Inner inner, String id, Limits limits, Instant now) {
        long current = inner.cooldownSecs.getOrDefault(id, 0L);
        long secs;
        if (current == 0L) secs = limits.cooldownBaseSecs();
        else secs = Math.min(saturatingMul2(current), limits.cooldownMaxSecs());
        inner.cooldownSecs.put(id, secs);
        inner.cooldownUntil.put(id, now.plusSeconds(secs));
        return secs;
    }

    private static long saturatingMul2(long v) {
        if (v > Long.MAX_VALUE / 2) return Long.MAX_VALUE;
        return v * 2;
    }

    private static AiErrorException classifySkips(List<SkipReason> states) {
        if (states == null || states.isEmpty()) return AiErrorException.allFailed(null);
        boolean allInvalid = true;
        boolean allCapped = true;
        Long cooling = null;
        for (SkipReason s : states) {
            if (s.kind != SkipReasonKind.INVALID) allInvalid = false;
            if (s.kind != SkipReasonKind.CAPPED) allCapped = false;
            if (s.kind == SkipReasonKind.COOLING && s.seconds != null) {
                cooling = cooling == null ? s.seconds : Math.min(cooling, s.seconds);
            }
        }
        if (allInvalid) {
            return AiErrorException.of("Unauthorized", "The saved provider key was rejected. Update it in Settings.");
        }
        if (allCapped) {
            return AiErrorException.of("DailyCap", "The local daily AI limit was reached. Try again tomorrow.");
        }
        return AiErrorException.allFailed(cooling);
    }

    private static AiErrorException classifyFailures(List<AttemptError> failures, Inner inner) {
        if (failures == null || failures.isEmpty()) return AiErrorException.allFailed(null);
        boolean allUnauthorized = true, allTimeout = true, allNetwork = true, allBad = true;
        for (AttemptError f : failures) {
            if (!(f instanceof AttemptError.Unauthorized)) allUnauthorized = false;
            if (!(f instanceof AttemptError.Timeout)) allTimeout = false;
            if (!(f instanceof AttemptError.Network)) allNetwork = false;
            if (!(f instanceof AttemptError.BadResponse || f instanceof AttemptError.ModelNotFound)) allBad = false;
        }
        if (allUnauthorized) {
            return AiErrorException.of("Unauthorized", "The saved provider key was rejected. Update it in Settings.");
        }
        if (allTimeout) return AiErrorException.of("Timeout", "The AI provider did not answer in time.");
        if (allNetwork) return AiErrorException.of("Network", "Could not reach the AI provider.");
        if (allBad) {
            return AiErrorException.of("BadResponse", "The AI provider returned an unusable answer. Check the model in Settings.");
        }
        Long retry = null;
        for (AttemptError f : failures) {
            if (f instanceof AttemptError.RateLimited rl && rl.retryAfterSeconds() != null) {
                retry = retry == null ? rl.retryAfterSeconds() : Math.min(retry, rl.retryAfterSeconds());
            }
        }
        Instant now = Instant.now();
        for (String id : AiTypes.PROVIDER_IDS) {
            Instant until = inner.cooldownUntil.get(id);
            if (until != null) {
                long secs = Math.max(0, Duration.between(now, until).getSeconds()) + 1;
                retry = retry == null ? secs : Math.min(retry, secs);
            }
        }
        return AiErrorException.allFailed(retry);
    }

    private AiStatus buildStatus(Inner inner, int dailyCap) {
        Instant now = clock.now();
        long nowMs = clock.nowEpochMillis();
        List<ProviderStatus> providers = new ArrayList<>();
        boolean anyKey = false;
        for (String id : AiTypes.PROVIDER_IDS) {
            ProviderConfig cfg = inner.config.providers() == null ? null : inner.config.providers().get(id);
            if (cfg == null) cfg = new ProviderConfig();
            boolean hasKey = cfg.hasKey();
            anyKey |= hasKey;
            String state;
            if (!hasKey) state = "no_key";
            else if (inner.invalid.contains(id)) state = "invalid_key";
            else if (inner.counts.getOrDefault(id, 0) >= dailyCap) state = "daily_cap";
            else if (inner.cooldownUntil.get(id) != null && inner.cooldownUntil.get(id).isAfter(now)) state = "cooling";
            else state = "ready";

            Long cooldownUntil = null;
            Instant until = inner.cooldownUntil.get(id);
            if (until != null && until.isAfter(now)) {
                long remainingMs = Math.max(0, Duration.between(now, until).toMillis());
                cooldownUntil = nowMs + remainingMs;
            }
            String model;
            if (inner.badModels.contains(id)) {
                model = inner.models.getOrDefault(id, AiProviders.defaultModel(id));
            } else {
                String cfgModel = cfg.model() == null ? null : cfg.model().trim();
                if (cfgModel != null && !cfgModel.isEmpty()) model = cfgModel;
                else model = inner.models.getOrDefault(id, AiProviders.defaultModel(id));
            }
            if (model == null) model = "";
            String baseUrl = AiTypes.PROVIDER_CUSTOM.equals(id) ? AiProviders.baseUrl(id, cfg) : "";
            providers.add(new ProviderStatus(
                    id,
                    AiTypes.providerName(id),
                    hasKey,
                    hasKey ? cfg.keyHint() : "",
                    model,
                    baseUrl,
                    state,
                    cooldownUntil));
        }
        return new AiStatus(List.copyOf(providers), inner.config.consent(), inner.config.consent() && anyKey);
    }

    private static void cachePut(Inner inner, long key, Overview overview) {
        inner.cache.removeIf(e -> e.key == key);
        inner.cache.addFirst(new CacheEntry(key, overview));
        while (inner.cache.size() > CACHE_MAX) inner.cache.removeLast();
    }

    private static Overview cacheGet(Inner inner, long key) {
        for (CacheEntry e : inner.cache) if (e.key == key) return e.overview;
        return null;
    }

    private static Overview intoOverview(ParsedOverview parsed, String provider, String model) {
        return new Overview(
                parsed.headline(),
                parsed.summary(),
                parsed.findings(),
                parsed.explanation(),
                parsed.tips(),
                provider,
                model == null ? "" : model);
    }

    private static TestResult failedTest(String message) {
        return new TestResult(false, message, "");
    }

    private static String staticProvider(String provider) {
        if (AiTypes.PROVIDER_GROQ.equals(provider)) return AiTypes.PROVIDER_GROQ;
        if (AiTypes.PROVIDER_GEMINI.equals(provider)) return AiTypes.PROVIDER_GEMINI;
        return AiTypes.PROVIDER_CUSTOM;
    }

    private void rollDay(Inner inner) {
        long today = clock.epochDay();
        if (inner.day != today) {
            inner.day = today;
            inner.counts.clear();
        }
    }
}
