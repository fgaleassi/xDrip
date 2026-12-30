package com.eveningoutpost.dexdrip.utilitymodels;

import android.graphics.Color;
import android.graphics.DashPathEffect;

import com.eveningoutpost.dexdrip.Home;
import com.eveningoutpost.dexdrip.models.BgReading;
import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import lecho.lib.hellocharts.model.Line;
import lecho.lib.hellocharts.model.PointValue;
import lecho.lib.hellocharts.model.ValueShape;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Optional read-only external forecast curve overlay fetched from Nightscout devicestatus
 * (device=glyc-curve). Feature-flagged and disabled by default.
 *
 * Strictly display-only: never writes to Nightscout, never stores BgReading records,
 * never affects alerts, statistics, calibration, or collectors.
 */
public final class ExternalForecastCurve {

    private static final String TAG = "ExternalForecastCurve";

    public static final String PREF_ENABLED = "show_external_forecast_curve";
    public static final String PREF_STATUS = "external_forecast_curve_status";
    public static final String PREF_NIGHTSCOUT_BASE = "cloud_storage_api_base";

    public static final String EXPECTED_DEVICE = "glyc-curve";
    public static final String LINE_TAG = "external_forecast";

    public static final long MAX_STALE_AGE_MS = 10L * 60_000L;
    public static final long MAX_FUTURE_SKEW_MS = 2L * 60_000L;

    public static final double MIN_PLAUSIBLE_MGDL = 20.0;
    public static final double MAX_PLAUSIBLE_MGDL = 600.0;

    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    static final long MIN_FETCH_INTERVAL_MS = 30_000L;
    static final long TIME_TICK_INTERVAL_MS = 45_000L;
    static final long MANUAL_DEBOUNCE_MS = 3_000L;

    // Distinct bright cyan/teal curve with diamond markers and dashed segments
    static final int CURVE_COLOR = Color.parseColor("#00E5FF");

    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static volatile ExecutorService executor;
    private static volatile OkHttpClient httpClient;

    private static final Object STATE_LOCK = new Object();
    private static volatile ForecastCurve cachedCurve = null;
    private static volatile long lastFetchSuccessMs = 0L;
    private static volatile long lastAttemptMs = 0L;
    private static volatile long lastSampleTimeMs = 0L;
    private static volatile String lastErrorCode = null;
    private static volatile String lastCurveSignature = "";

    private ExternalForecastCurve() {
    }

    public static final class ForecastPoint {
        public final int tMin;
        public final double valueMgDl;

        public ForecastPoint(final int tMin, final double valueMgDl) {
            this.tMin = tMin;
            this.valueMgDl = valueMgDl;
        }
    }

    public static final class ForecastCurve {
        public final long sampleTimeMs;
        public final List<ForecastPoint> points;
        public final boolean fromPredBGsFallback;

        public ForecastCurve(final long sampleTimeMs, final List<ForecastPoint> points, final boolean fromPredBGsFallback) {
            this.sampleTimeMs = sampleTimeMs;
            this.points = Collections.unmodifiableList(new ArrayList<>(points));
            this.fromPredBGsFallback = fromPredBGsFallback;
        }

        public boolean isFresh(final long nowMs) {
            final long ageMs = nowMs - sampleTimeMs;
            if (ageMs > MAX_STALE_AGE_MS) {
                return false;
            }
            return (sampleTimeMs - nowMs) <= MAX_FUTURE_SKEW_MS;
        }

        String signature() {
            final StringBuilder sb = new StringBuilder();
            sb.append(sampleTimeMs).append(':').append(fromPredBGsFallback ? '1' : '0');
            for (ForecastPoint p : points) {
                sb.append('|').append(p.tMin).append('=').append(Math.round(p.valueMgDl * 10.0));
            }
            return sb.toString();
        }
    }

    public static final class ParseResult {
        public final ForecastCurve curve;
        public final long sampleTimeMs;
        public final String errorCode;

        private ParseResult(final ForecastCurve curve, final long sampleTimeMs, final String errorCode) {
            this.curve = curve;
            this.sampleTimeMs = sampleTimeMs;
            this.errorCode = errorCode;
        }

        public static ParseResult ok(final ForecastCurve curve) {
            return new ParseResult(curve, curve.sampleTimeMs, null);
        }

        public static ParseResult error(final String errorCode, final long sampleTimeMs) {
            return new ParseResult(null, sampleTimeMs, errorCode);
        }
    }

    public static final class NightscoutTarget {
        public final HttpUrl requestUrl;
        public final String apiSecretSha1;
        public final String errorCode;

        private NightscoutTarget(final HttpUrl requestUrl, final String apiSecretSha1, final String errorCode) {
            this.requestUrl = requestUrl;
            this.apiSecretSha1 = apiSecretSha1;
            this.errorCode = errorCode;
        }

        public static NightscoutTarget ok(final HttpUrl requestUrl, final String apiSecretSha1) {
            return new NightscoutTarget(requestUrl, apiSecretSha1, null);
        }

        public static NightscoutTarget error(final String errorCode) {
            return new NightscoutTarget(null, null, errorCode);
        }

        public boolean isValid() {
            return requestUrl != null && errorCode == null;
        }
    }

    public static final class HttpResult {
        public final int statusCode;
        public final String body;
        public final String errorCode;

        public HttpResult(final int statusCode, final String body, final String errorCode) {
            this.statusCode = statusCode;
            this.body = body;
            this.errorCode = errorCode;
        }
    }

    public interface HttpFetcher {
        HttpResult get(NightscoutTarget target);
    }

    public static boolean isEnabled() {
        return Pref.getBooleanDefaultFalse(PREF_ENABLED);
    }

    public static void clearCache() {
        synchronized (STATE_LOCK) {
            cachedCurve = null;
            lastCurveSignature = "";
            lastErrorCode = null;
            lastSampleTimeMs = 0L;
        }
    }

    static void resetForTests() {
        synchronized (STATE_LOCK) {
            cachedCurve = null;
            lastFetchSuccessMs = 0L;
            lastAttemptMs = 0L;
            lastSampleTimeMs = 0L;
            lastErrorCode = null;
            lastCurveSignature = "";
        }
        IN_FLIGHT.set(false);
    }

    static void setCachedCurveForTests(final ForecastCurve curve) {
        synchronized (STATE_LOCK) {
            cachedCurve = curve;
            lastSampleTimeMs = curve != null ? curve.sampleTimeMs : 0L;
            lastCurveSignature = curve != null ? curve.signature() : "";
        }
    }

    static ForecastCurve getCachedCurve() {
        return cachedCurve;
    }

    public static String getLastErrorCode() {
        return lastErrorCode;
    }

    public static long getLastFetchSuccessMs() {
        return lastFetchSuccessMs;
    }

    public static long getLastSampleTimeMs() {
        return lastSampleTimeMs;
    }

    /**
     * Trigger a non-blocking, rate-limited foreground refresh if and only if the feature is enabled.
     * Intended to be called from Home.updateCurrentBgInfo (which only runs while Home is visible)
     * or when toggled/tapped in Settings.
     */
    public static void maybeRefreshAsync(final String source) {
        maybeRefreshAsync(source, null);
    }

    public static void maybeRefreshAsync(final String source, final Runnable onComplete) {
        if (!isEnabled()) {
            return;
        }
        final long nowMs = JoH.tsl();
        final boolean manual = "settings_enabled".equals(source) || "settings_manual".equals(source);
        if (!shouldAttemptFetch(source, nowMs, getLatestBgTimestampMs(), manual)) {
            if (onComplete != null) {
                JoH.runOnUiThread(onComplete);
            }
            return;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        synchronized (STATE_LOCK) {
            lastAttemptMs = nowMs;
        }
        final String rawBaseSetting = Pref.getString(PREF_NIGHTSCOUT_BASE, "");
        try {
            getExecutor().execute(() -> {
                try {
                    if (!isEnabled()) {
                        return;
                    }
                    final boolean changed = fetchOnce(rawBaseSetting, JoH.tsl(), ExternalForecastCurve::executeHttpGet);
                    if (changed && isEnabled()) {
                        Home.staticRefreshBGChartsOnIdle();
                    }
                } catch (Throwable t) {
                    recordFailure("internal_error", 0L);
                    UserError.Log.d(TAG, "External forecast refresh error: internal_error");
                } finally {
                    IN_FLIGHT.set(false);
                    if (onComplete != null) {
                        JoH.runOnUiThread(onComplete);
                    }
                }
            });
        } catch (Throwable t) {
            IN_FLIGHT.set(false);
            recordFailure("internal_error", 0L);
            if (onComplete != null) {
                JoH.runOnUiThread(onComplete);
            }
        }
    }

    static boolean shouldAttemptFetch(final String source, final long nowMs, final long latestBgTsMs, final boolean manual) {
        final long prevAttempt = lastAttemptMs;
        final long elapsed = nowMs - prevAttempt;
        if (prevAttempt > 0L && elapsed >= 0L) {
            final long minInterval = manual
                    ? MANUAL_DEBOUNCE_MS
                    : ("time tick".equals(source) ? TIME_TICK_INTERVAL_MS : MIN_FETCH_INTERVAL_MS);
            if (elapsed < minInterval) {
                return false;
            }
        }
        if (!manual && "time tick".equals(source)) {
            final ForecastCurve current = cachedCurve;
            if (current != null && current.isFresh(nowMs)) {
                final long ageMs = nowMs - current.sampleTimeMs;
                final boolean nearExpiry = ageMs >= (MAX_STALE_AGE_MS - 2L * 60_000L);
                final boolean coversLatestBg = latestBgTsMs <= 0L
                        || current.sampleTimeMs >= (latestBgTsMs - 60_000L);
                if (coversLatestBg && !nearExpiry) {
                    return false;
                }
            }
        }
        return true;
    }

    private static long getLatestBgTimestampMs() {
        try {
            final BgReading last = BgReading.lastNoSenssor();
            return last != null ? last.timestamp : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * Executes a single read-only fetch + parse cycle using the supplied HttpFetcher.
     * Fail-closed: any fetch/parse/stale error clears the cached curve so nothing stale is drawn.
     *
     * @return true if the visible curve changed (appeared, updated, or was cleared).
     */
    static boolean fetchOnce(final String rawBaseSetting, final long nowMs, final HttpFetcher fetcher) {
        final NightscoutTarget target = parseNightscoutTarget(rawBaseSetting);
        if (!target.isValid()) {
            return recordFailure(target.errorCode, 0L);
        }

        final HttpResult httpResult;
        try {
            httpResult = fetcher.get(target);
        } catch (Throwable t) {
            return recordFailure("network_error", 0L);
        }

        if (httpResult == null) {
            return recordFailure("network_error", 0L);
        }
        if (httpResult.errorCode != null) {
            return recordFailure(httpResult.errorCode, 0L);
        }
        if (httpResult.statusCode >= 300 && httpResult.statusCode < 400) {
            return recordFailure("redirect_blocked", 0L);
        }
        if (httpResult.statusCode < 200 || httpResult.statusCode >= 300) {
            return recordFailure("http_" + httpResult.statusCode, 0L);
        }

        final ParseResult parsed = parsePayload(httpResult.body, nowMs);
        if (parsed.curve == null) {
            return recordFailure(parsed.errorCode != null ? parsed.errorCode : "malformed_payload", parsed.sampleTimeMs);
        }

        final String newSig = parsed.curve.signature();
        final boolean changed;
        synchronized (STATE_LOCK) {
            changed = !newSig.equals(lastCurveSignature);
            cachedCurve = parsed.curve;
            lastCurveSignature = newSig;
            lastFetchSuccessMs = nowMs;
            lastSampleTimeMs = parsed.curve.sampleTimeMs;
            lastErrorCode = null;
        }
        return changed;
    }

    private static boolean recordFailure(final String errorCode, final long observedSampleTimeMs) {
        final boolean hadCurve;
        synchronized (STATE_LOCK) {
            hadCurve = cachedCurve != null;
            cachedCurve = null;
            lastCurveSignature = "";
            lastErrorCode = errorCode;
            if (observedSampleTimeMs > 0L) {
                lastSampleTimeMs = observedSampleTimeMs;
            }
        }
        return hadCurve;
    }

    private static HttpResult executeHttpGet(final NightscoutTarget target) {
        final Request.Builder reqBuilder = new Request.Builder()
                .url(target.requestUrl)
                .get()
                .header("Accept", "application/json");
        if (target.apiSecretSha1 != null && !target.apiSecretSha1.isEmpty()) {
            reqBuilder.header("api-secret", target.apiSecretSha1);
        }

        try (Response response = getHttpClient().newCall(reqBuilder.build()).execute()) {
            final int code = response.code();
            if (code >= 300 && code < 400) {
                return new HttpResult(code, null, "redirect_blocked");
            }
            if (code < 200 || code >= 300) {
                return new HttpResult(code, null, "http_" + code);
            }
            final ResponseBody body = response.body();
            if (body == null) {
                return new HttpResult(code, null, "empty_response");
            }
            final String text = readBoundedUtf8(body.byteStream(), MAX_RESPONSE_BYTES);
            if (text == null) {
                return new HttpResult(code, null, "response_too_large");
            }
            return new HttpResult(code, text, null);
        } catch (InterruptedIOException e) {
            return new HttpResult(0, null, "timeout");
        } catch (IOException e) {
            return new HttpResult(0, null, "network_error");
        } catch (Throwable t) {
            return new HttpResult(0, null, "network_error");
        }
    }

    static String readBoundedUtf8(final InputStream in, final int maxBytes) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * Parses xDrip's existing Nightscout base URL setting (`cloud_storage_api_base`) into a
     * sanitized HTTPS GET target for `/api/v1/devicestatus.json?find[device]=glyc-curve&count=1`.
     * Strips credentials from the URL and hashes userInfo into the `api-secret` header.
     */
    public static NightscoutTarget parseNightscoutTarget(final String rawBaseSetting) {
        if (rawBaseSetting == null) {
            return NightscoutTarget.error("not_configured");
        }
        final String trimmed = rawBaseSetting.trim();
        if (trimmed.isEmpty()) {
            return NightscoutTarget.error("not_configured");
        }
        final String[] tokens = trimmed.split("\\s+");
        String firstEntry = "";
        for (String tok : tokens) {
            if (tok != null && !tok.trim().isEmpty()) {
                firstEntry = tok.trim();
                break;
            }
        }
        if (firstEntry.isEmpty()) {
            return NightscoutTarget.error("not_configured");
        }
        if (firstEntry.contains("{YOUR-SITE}")
                || firstEntry.contains("yourpassphrase")
                || firstEntry.contains("{")
                || firstEntry.contains("}")) {
            return NightscoutTarget.error("not_configured");
        }

        final HttpUrl parsed = HttpUrl.parse(firstEntry);
        if (parsed == null || parsed.host().isEmpty()) {
            return NightscoutTarget.error("invalid_url");
        }
        if (!"https".equalsIgnoreCase(parsed.scheme())) {
            return NightscoutTarget.error("https_required");
        }

        final String username = parsed.username();
        final String password = parsed.password();
        final String rawUserInfo;
        if (!password.isEmpty()) {
            rawUserInfo = username + ":" + password;
        } else {
            rawUserInfo = username;
        }

        final String apiSecretSha1;
        if (!rawUserInfo.isEmpty()) {
            apiSecretSha1 = sha1Hex(rawUserInfo);
            if (apiSecretSha1 == null) {
                return NightscoutTarget.error("internal_error");
            }
        } else {
            apiSecretSha1 = null;
        }

        final String tokenParam = (apiSecretSha1 == null) ? parsed.queryParameter("token") : null;

        String path = parsed.encodedPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        final String targetPath;
        if (path.endsWith("/api/v1")) {
            targetPath = path + "/devicestatus.json";
        } else {
            targetPath = path + "/api/v1/devicestatus.json";
        }

        final HttpUrl.Builder urlBuilder = parsed.newBuilder()
                .username("")
                .password("")
                .encodedPath(targetPath)
                .query(null)
                .fragment(null)
                .addQueryParameter("find[device]", EXPECTED_DEVICE)
                .addQueryParameter("count", "1");

        if (tokenParam != null && !tokenParam.trim().isEmpty()) {
            urlBuilder.addQueryParameter("token", tokenParam.trim());
        }

        return NightscoutTarget.ok(urlBuilder.build(), apiSecretSha1);
    }

    static String sha1Hex(final String input) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-1");
            final byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    /**
     * Parses a Nightscout devicestatus JSON payload (either single-element array or object).
     * Validates device, sample_time freshness, finite plausible values, and uses
     * openaps.suggested.predBGs fallback ONLY when glycCurve is absent.
     */
    public static ParseResult parsePayload(final String jsonBody, final long nowMs) {
        if (jsonBody == null || jsonBody.trim().isEmpty()) {
            return ParseResult.error("empty_response", 0L);
        }

        final JSONObject doc;
        try {
            final String trimmed = jsonBody.trim();
            if (trimmed.startsWith("[")) {
                final JSONArray arr = new JSONArray(trimmed);
                if (arr.length() == 0) {
                    return ParseResult.error("no_data", 0L);
                }
                final Object first = arr.get(0);
                if (!(first instanceof JSONObject)) {
                    return ParseResult.error("malformed_payload", 0L);
                }
                doc = (JSONObject) first;
            } else if (trimmed.startsWith("{")) {
                doc = new JSONObject(trimmed);
            } else {
                return ParseResult.error("malformed_payload", 0L);
            }
        } catch (JSONException e) {
            return ParseResult.error("malformed_payload", 0L);
        }

        if (doc.has("device") && !doc.isNull("device")) {
            final Object devObj = doc.opt("device");
            if (!(devObj instanceof String) || !EXPECTED_DEVICE.equals(devObj)) {
                return ParseResult.error("unexpected_device", 0L);
            }
        }

        final boolean hasGlycCurveKey = doc.has("glycCurve") && !doc.isNull("glycCurve");
        final JSONObject glycCurveObj;
        if (hasGlycCurveKey) {
            final Object raw = doc.opt("glycCurve");
            if (!(raw instanceof JSONObject)) {
                return ParseResult.error("malformed_payload", 0L);
            }
            glycCurveObj = (JSONObject) raw;
        } else {
            glycCurveObj = null;
        }

        final long sampleTimeMs = extractSampleTimeMs(doc, glycCurveObj);
        if (sampleTimeMs <= 0L) {
            return ParseResult.error("missing_sample_time", 0L);
        }

        final long ageMs = nowMs - sampleTimeMs;
        if (ageMs > MAX_STALE_AGE_MS) {
            return ParseResult.error("stale_curve", sampleTimeMs);
        }
        if ((sampleTimeMs - nowMs) > MAX_FUTURE_SKEW_MS) {
            return ParseResult.error("future_curve", sampleTimeMs);
        }

        final List<ForecastPoint> points;
        final boolean fromFallback;
        if (hasGlycCurveKey) {
            points = parseGlycCurvePoints(glycCurveObj);
            fromFallback = false;
        } else {
            points = parsePredBGsFallbackPoints(doc);
            fromFallback = true;
        }

        if (points == null) {
            return ParseResult.error("malformed_payload", sampleTimeMs);
        }
        if (points.isEmpty()) {
            return ParseResult.error("no_points", sampleTimeMs);
        }

        return ParseResult.ok(new ForecastCurve(sampleTimeMs, points, fromFallback));
    }

    private static long extractSampleTimeMs(final JSONObject doc, final JSONObject glycCurveObj) {
        if (glycCurveObj != null && glycCurveObj.has("sample_time") && !glycCurveObj.isNull("sample_time")) {
            return parseIsoTimestampMs(optNonEmptyString(glycCurveObj, "sample_time"));
        }
        final long createdAt = parseIsoTimestampMs(optNonEmptyString(doc, "created_at"));
        if (createdAt > 0L) {
            return createdAt;
        }
        if (glycCurveObj == null) {
            final JSONObject openaps = doc.optJSONObject("openaps");
            if (openaps != null) {
                final JSONObject suggested = openaps.optJSONObject("suggested");
                if (suggested != null) {
                    final long suggestedTs = parseIsoTimestampMs(optNonEmptyString(suggested, "timestamp"));
                    if (suggestedTs > 0L) {
                        return suggestedTs;
                    }
                }
            }
        }
        final Object mills = doc.opt("mills");
        if (mills instanceof Number) {
            final long v = ((Number) mills).longValue();
            if (v > 0L) {
                return v;
            }
        }
        final Object date = doc.opt("date");
        if (date instanceof Number) {
            final long v = ((Number) date).longValue();
            if (v > 0L) {
                return v;
            }
        }
        return -1L;
    }

    private static String optNonEmptyString(final JSONObject obj, final String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        final Object val = obj.opt(key);
        if (!(val instanceof String)) {
            return null;
        }
        final String s = ((String) val).trim();
        return s.isEmpty() ? null : s;
    }

    static long parseIsoTimestampMs(final String iso) {
        if (iso == null || iso.trim().isEmpty()) {
            return -1L;
        }
        final String trimmed = iso.trim();
        try {
            return Instant.parse(trimmed).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        // Support offsets without colon (e.g. +0000 / -0500)
        if (trimmed.length() > 5) {
            final int len = trimmed.length();
            final char sign = trimmed.charAt(len - 5);
            if ((sign == '+' || sign == '-')
                    && Character.isDigit(trimmed.charAt(len - 4))
                    && Character.isDigit(trimmed.charAt(len - 3))
                    && Character.isDigit(trimmed.charAt(len - 2))
                    && Character.isDigit(trimmed.charAt(len - 1))) {
                final String normalized = trimmed.substring(0, len - 2) + ":" + trimmed.substring(len - 2);
                try {
                    return OffsetDateTime.parse(normalized).toInstant().toEpochMilli();
                } catch (DateTimeParseException ignored) {
                }
            }
        }
        return -1L;
    }

    private static List<ForecastPoint> parseGlycCurvePoints(final JSONObject glycCurveObj) {
        final Object rawPoints = glycCurveObj.opt("points");
        if (!(rawPoints instanceof JSONArray)) {
            return null;
        }
        final JSONArray arr = (JSONArray) rawPoints;
        final List<ForecastPoint> result = new ArrayList<>();
        final boolean[] seen = new boolean[31];

        for (int i = 0; i < arr.length(); i++) {
            final Object item = arr.opt(i);
            if (!(item instanceof JSONObject)) {
                return null;
            }
            final JSONObject pt = (JSONObject) item;
            final Integer tMin = extractValidHorizonMin(pt.opt("t_min"));
            if (tMin == null || seen[tMin]) {
                return null;
            }
            final Double value = extractPlausibleMgDl(pt.opt("value"));
            if (value == null) {
                return null;
            }
            seen[tMin] = true;
            result.add(new ForecastPoint(tMin, value));
        }

        Collections.sort(result, Comparator.comparingInt(p -> p.tMin));
        return result;
    }

    private static List<ForecastPoint> parsePredBGsFallbackPoints(final JSONObject doc) {
        final JSONObject openaps = doc.optJSONObject("openaps");
        if (openaps == null) {
            return null;
        }
        final JSONObject suggested = openaps.optJSONObject("suggested");
        if (suggested == null) {
            return null;
        }
        final JSONObject predBGs = suggested.optJSONObject("predBGs");
        if (predBGs == null) {
            return null;
        }

        JSONArray series = predBGs.optJSONArray("IOB");
        if (series == null) {
            final TreeSet<String> sortedKeys = new TreeSet<>();
            final Iterator<String> keys = predBGs.keys();
            while (keys.hasNext()) {
                sortedKeys.add(keys.next());
            }
            for (String k : sortedKeys) {
                final Object candidate = predBGs.opt(k);
                if (candidate instanceof JSONArray) {
                    series = (JSONArray) candidate;
                    break;
                }
            }
        }
        if (series == null) {
            return null;
        }

        final List<ForecastPoint> result = new ArrayList<>();
        final int maxIdx = Math.min(6, series.length() - 1);
        for (int idx = 1; idx <= maxIdx; idx++) {
            if (series.isNull(idx)) {
                // Missing horizon in array -> gap, do not interpolate
                continue;
            }
            final Double value = extractPlausibleMgDl(series.opt(idx));
            if (value == null) {
                return null;
            }
            result.add(new ForecastPoint(idx * 5, value));
        }
        return result;
    }

    private static Integer extractValidHorizonMin(final Object raw) {
        if (!(raw instanceof Number)) {
            return null;
        }
        final double d = ((Number) raw).doubleValue();
        if (!Double.isFinite(d)) {
            return null;
        }
        final int rounded = (int) Math.round(d);
        if (Math.abs(d - rounded) > 1e-9) {
            return null;
        }
        if (rounded < 5 || rounded > 30 || (rounded % 5) != 0) {
            return null;
        }
        return rounded;
    }

    private static Double extractPlausibleMgDl(final Object raw) {
        if (!(raw instanceof Number)) {
            return null;
        }
        final double v = ((Number) raw).doubleValue();
        if (!Double.isFinite(v)) {
            return null;
        }
        if (v < MIN_PLAUSIBLE_MGDL || v > MAX_PLAUSIBLE_MGDL) {
            return null;
        }
        return v;
    }

    /**
     * Builds HelloCharts Line objects for the currently cached curve if the feature is enabled,
     * the cached curve is fresh at render time, and its sample_time falls within the chart window.
     */
    public static List<Line> buildChartLines(final boolean doMgdl, final long nowMs,
                                             final long loadedStartMs, final long loadedEndMs) {
        if (!isEnabled()) {
            return Collections.emptyList();
        }
        final ForecastCurve curve = cachedCurve;
        if (curve == null || !curve.isFresh(nowMs)) {
            return Collections.emptyList();
        }
        if (curve.sampleTimeMs < loadedStartMs || curve.sampleTimeMs > (loadedEndMs + MAX_FUTURE_SKEW_MS)) {
            return Collections.emptyList();
        }
        return buildLines(curve, doMgdl, nowMs);
    }

    /**
     * Pure helper converting a ForecastCurve into one or more HelloCharts Lines.
     * Re-validates freshness at render time and splits gaps (> 5 min between points)
     * into separate Line objects so HelloCharts never interpolates across missing horizons.
     */
    public static List<Line> buildLines(final ForecastCurve curve, final boolean doMgdl, final long nowMs) {
        if (curve == null || !curve.isFresh(nowMs) || curve.points.isEmpty()) {
            return Collections.emptyList();
        }

        final double yScale = doMgdl ? 1.0 : Constants.MGDL_TO_MMOLL;
        final List<Line> lines = new ArrayList<>();
        List<PointValue> currentSegment = new ArrayList<>();
        int prevTMin = -1;

        for (ForecastPoint p : curve.points) {
            if (prevTMin >= 0 && (p.tMin - prevTMin) != 5) {
                addStyledSegment(lines, currentSegment);
                currentSegment = new ArrayList<>();
            }
            final long pointTimeMs = curve.sampleTimeMs + (p.tMin * 60_000L);
            final double x = ((double) pointTimeMs) / BgGraphBuilder.FUZZER;
            final float y = (float) (p.valueMgDl * yScale);
            currentSegment.add(new HPointValue(x, y));
            prevTMin = p.tMin;
        }
        addStyledSegment(lines, currentSegment);

        return lines;
    }

    private static void addStyledSegment(final List<Line> lines, final List<PointValue> segment) {
        if (segment.isEmpty()) {
            return;
        }
        final Line line = new Line(segment);
        line.setTag(LINE_TAG);
        line.setColor(CURVE_COLOR);
        line.setShape(ValueShape.DIAMOND);
        line.setHasPoints(true);
        line.setPointRadius(3);
        line.setHasLabels(false);
        line.setCubic(false);
        if (segment.size() >= 2) {
            line.setHasLines(true);
            line.setStrokeWidth(2);
            line.setPathEffect(new DashPathEffect(new float[]{10f, 6f}, 0));
        } else {
            line.setHasLines(false);
        }
        lines.add(line);
    }

    /**
     * Produces a sanitized, credential-free status line for the Settings screen.
     */
    public static String formatStatusSummary(final boolean enabled, final long nowMs) {
        if (!enabled) {
            return "Disabled (off by default)";
        }

        final ForecastCurve curve;
        final long fetchMs;
        final long sampleMs;
        final String err;
        synchronized (STATE_LOCK) {
            curve = cachedCurve;
            fetchMs = lastFetchSuccessMs;
            sampleMs = lastSampleTimeMs;
            err = lastErrorCode;
        }

        final StringBuilder sb = new StringBuilder();
        sb.append("Last fetch: ");
        if (fetchMs > 0L) {
            final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
            sb.append(fmt.format(new Date(fetchMs)));
        } else {
            sb.append("never");
        }

        sb.append(" | Curve: ");
        if (curve != null && curve.isFresh(nowMs)) {
            final long ageMin = Math.max(0L, (nowMs - curve.sampleTimeMs) / 60_000L);
            sb.append(ageMin).append("m old (").append(curve.points.size()).append(" pts)");
        } else if (sampleMs > 0L) {
            final long ageMin = (nowMs - sampleMs) / 60_000L;
            if (ageMin < 0L) {
                sb.append("future (hidden)");
            } else {
                sb.append(ageMin).append("m old (stale, hidden)");
            }
        } else {
            sb.append("none");
        }

        if (err != null && !err.isEmpty()) {
            sb.append(" | Error: ").append(err);
        } else {
            sb.append(" | Error: none");
        }
        return sb.toString();
    }

    public static String formatStatusSummary(final long nowMs) {
        return formatStatusSummary(isEnabled(), nowMs);
    }

    private static ExecutorService getExecutor() {
        ExecutorService local = executor;
        if (local == null) {
            synchronized (ExternalForecastCurve.class) {
                local = executor;
                if (local == null) {
                    final ThreadFactory tf = r -> {
                        final Thread t = new Thread(r, "xdrip-ext-forecast");
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY);
                        return t;
                    };
                    local = Executors.newSingleThreadExecutor(tf);
                    executor = local;
                }
            }
        }
        return local;
    }

    private static OkHttpClient getHttpClient() {
        OkHttpClient local = httpClient;
        if (local == null) {
            synchronized (ExternalForecastCurve.class) {
                local = httpClient;
                if (local == null) {
                    local = OkHttpWrapper.getClient().newBuilder()
                            .connectTimeout(4, TimeUnit.SECONDS)
                            .readTimeout(4, TimeUnit.SECONDS)
                            .writeTimeout(4, TimeUnit.SECONDS)
                            .callTimeout(5, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(false)
                            .followRedirects(false)
                            .followSslRedirects(false)
                            .build();
                    httpClient = local;
                }
            }
        }
        return local;
    }
}
