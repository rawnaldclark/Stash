// Host test of Tuning's engine core (stash_tuning_core.h, the code the app's JNI layer runs), for
// CI: no phone, no JVM. It is what catches a re-vendored Signalsmith header that lost the STASH
// PATCH (every retuned partial 0.4 to 3 Hz off), a block size that lets bass notes pull on each
// other, and a reported latency that no longer matches the real delay (position compensation and
// the end-of-stream tail rely on it). SignalsmithPitchStageTest checks the same on a phone.
//
// Each run goes through the stage the way the output stage drives it: chunks of 2048 frames, then
// the stage's latency of silence. Exit code 0 when every check passes.
//
// Since 2026-12-15 a song's ratio is fixed for the whole song and differs from song to song (the
// reference over the song's own measured tuning), and a gapless join hands over to a second stage
// (FloatDspChain.handOver). So this also checks: pitch to a hundredth of a semitone at ratios
// other than 432/440, that a fresh stage is silent until its latency and a stage fed silence has
// given everything up after its latency, and the join itself: the first song's last notes are not
// bent towards the next song's ratio, the next song is at its own from its first, and the level
// across the seam has no hole and no bump.

#include <cmath>
#include <cstdio>
#include <vector>

#include "stash_tuning_core.h"

namespace {

constexpr int kChannels = 2;
constexpr int kChunk = 2048;  // ConvertingWriter.DEFAULT_CHUNK_FRAMES
constexpr double kPi = 3.14159265358979323846;
constexpr double kFactor = 432.0 / 440.0;
// A partial lands within this many cents of where it should. Bass notes sit on few FFT bins of the
// 3 s analysis, so the measurement itself is good to about a cent there; from 200 Hz up it is far
// finer, and so is the engine (measured: 0.03 cents at worst).
constexpr double kPitchToleranceCents = 0.25;
constexpr double kBassPitchToleranceCents = 1.5;
constexpr double kBassBelowHz = 200.0;
constexpr double kDelayToleranceMs = 1.0;
constexpr double kEdgeToleranceMs = 5.0;

int failures = 0;

void check(bool ok, const char *what) {
    if (!ok) {
        ++failures;
        std::printf("  FAIL: %s\n", what);
    }
}

// Feeds frames [from, from + count) of x (silence past its end) to t in chunks, both channels the
// same; channel 0 of what comes out goes to y at the same frames, added to what is there.
void feed(stash_tuning::Tuner *t, const std::vector<double> &x, int from, int count, std::vector<double> &y) {
    const int n = static_cast<int>(x.size());
    for (int f = from; f < from + count; f += kChunk) {
        const int frames = from + count - f < kChunk ? from + count - f : kChunk;
        stash_tuning::reserve(t, frames);
        for (int i = 0; i < frames; ++i) {
            const float v = f + i >= 0 && f + i < n ? static_cast<float>(x[f + i]) : 0.0f;
            t->in[i * kChannels] = v;
            t->in[i * kChannels + 1] = v;
        }
        check(stash_tuning::process(t, frames) == stash_tuning::Result::kOk, "chunk processed cleanly");
        for (int i = 0; i < frames; ++i) y[f + i] += t->out[i * kChannels];
    }
}

// Runs channel-0 signal x (n frames, copied to both channels) through a fresh stage at factor;
// returns channel 0 of the n + latency frames out.
std::vector<double> run(int rate, const std::vector<double> &x, int &latencyOut, double factor = kFactor) {
    stash_tuning::Tuner *t = stash_tuning::create(kChannels, rate);
    if (t == nullptr) {
        check(false, "stage created");
        latencyOut = 0;
        return {};
    }
    stash_tuning::setFactor(t, static_cast<float>(factor));
    const int latency = stash_tuning::latency(t);
    latencyOut = latency;
    const int n = static_cast<int>(x.size());
    std::vector<double> y(n + latency, 0.0);
    feed(t, x, 0, n + latency, y);
    stash_tuning::destroy(t);
    return y;
}

void fft(std::vector<double> &re, std::vector<double> &im) {
    const size_t n = re.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        const double ang = -2 * kPi / static_cast<double>(len);
        for (size_t i = 0; i < n; i += len) {
            for (size_t k = 0; k < len / 2; ++k) {
                const double cr = std::cos(ang * k), ci = std::sin(ang * k);
                const size_t a = i + k, b = i + k + len / 2;
                const double xr = re[b] * cr - im[b] * ci;
                const double xi = re[b] * ci + im[b] * cr;
                re[b] = re[a] - xr;
                im[b] = im[a] - xi;
                re[a] += xr;
                im[a] += xi;
            }
        }
    }
}

// The strongest peak within 3 Hz of hz in mag, refined by a parabola through log magnitudes.
double peakNear(const std::vector<double> &mag, double hz, double binHz) {
    int lo = static_cast<int>((hz - 3.0) / binHz), hi = static_cast<int>((hz + 3.0) / binHz);
    if (lo < 1) lo = 1;
    if (hi > static_cast<int>(mag.size()) - 2) hi = static_cast<int>(mag.size()) - 2;
    int k = lo;
    for (int i = lo; i <= hi; ++i) {
        if (mag[i] > mag[k]) k = i;
    }
    const double a = std::log(mag[k - 1] + 1e-30), b = std::log(mag[k] + 1e-30), c = std::log(mag[k + 1] + 1e-30);
    const double d = a - 2 * b + c;
    const double offset = std::fabs(d) < 1e-12 ? 0.0 : 0.5 * (a - c) / d;
    return (k + offset) * binHz;
}

double centsApart(double got, double want) { return 1200.0 * std::log2(got / want); }

// Every partial of partials comes out at hz x factor, to the cent.
void checkPitch(int rate, const std::vector<double> &partials, double factor = kFactor) {
    const int n = rate * 4;
    std::vector<double> x(n, 0.0);
    for (int f = 0; f < n; ++f) {
        for (double p : partials) x[f] += 0.15 * std::sin(2 * kPi * p * f / rate);
    }
    int latency = 0;
    const std::vector<double> y = run(rate, x, latency, factor);
    if (y.empty()) return;
    // A clean stretch from 0.5 s after the stage filled up, a power of two long, Hann-windowed
    // and zero-padded 4x.
    const size_t segment = rate > 48000 ? (1u << 18) : (1u << 17);
    const size_t start = static_cast<size_t>(latency + rate / 2);
    const size_t pad = segment * 4;
    std::vector<double> re(pad, 0.0), im(pad, 0.0);
    for (size_t i = 0; i < segment; ++i) {
        re[i] = y[start + i] * (0.5 - 0.5 * std::cos(2 * kPi * i / (segment - 1)));
    }
    fft(re, im);
    std::vector<double> mag(pad / 2);
    for (size_t i = 0; i < pad / 2; ++i) mag[i] = std::sqrt(re[i] * re[i] + im[i] * im[i]);
    const double binHz = static_cast<double>(rate) / pad;
    std::printf("%d Hz, ratio %.6f, latency %d:", rate, factor, latency);
    for (double p : partials) {
        const double want = p * factor;
        const double got = peakNear(mag, want, binHz);
        const double off = centsApart(got, want);
        const double tolerance = want < kBassBelowHz ? kBassPitchToleranceCents : kPitchToleranceCents;
        std::printf(" %.2f -> %.3f (want %.3f, %+.3f c)", p, got, want, off);
        char what[112];
        std::snprintf(what, sizeof what, "%.2f Hz at %d Hz within %.2f cents of %.3f", p, rate, tolerance, want);
        if (std::fabs(off) > tolerance) {
            std::printf("\n");
            check(false, what);
        }
    }
    std::printf("\n");
}

// The frequency of the strongest partial near hz in s[from, from + count), Hann-windowed.
double toneNear(const std::vector<double> &s, int from, int count, double hz, int rate) {
    size_t pad = 1;
    while (pad < static_cast<size_t>(count) * 8) pad <<= 1;
    std::vector<double> re(pad, 0.0), im(pad, 0.0);
    for (int i = 0; i < count; ++i) re[i] = s[from + i] * (0.5 - 0.5 * std::cos(2 * kPi * i / (count - 1)));
    fft(re, im);
    std::vector<double> mag(pad / 2);
    for (size_t i = 0; i < pad / 2; ++i) mag[i] = std::sqrt(re[i] * re[i] + im[i] * im[i]);
    const double binHz = static_cast<double>(rate) / pad;
    // peakNear looks 3 Hz either side; here the two songs' ratios put the tone up to 40 Hz apart.
    int lo = static_cast<int>((hz - 40.0) / binHz), hi = static_cast<int>((hz + 40.0) / binHz), k = lo;
    for (int i = lo; i <= hi; ++i) {
        if (mag[i] > mag[k]) k = i;
    }
    return peakNear(mag, k * binHz, binHz);
}

double rmsOf(const std::vector<double> &s, int from, int count) {
    double e = 0;
    for (int i = 0; i < count; ++i) e += s[from + i] * s[from + i];
    return std::sqrt(e / count);
}

double db(double ratio) { return 20.0 * std::log10(ratio + 1e-12); }

// What FloatDspChain.handOver relies on. A fresh stage puts out nothing until its latency has
// passed, so the next song doesn't sound over the end of the last one; and a stage fed silence has
// given up all of the song within its latency, so nothing of the last song is cut off.
void checkEdges(int rate) {
    const int n = rate * 2;
    std::vector<double> x(n);
    for (int f = 0; f < n; ++f) x[f] = 0.3 * std::sin(2 * kPi * 440.0 * f / rate) + 0.2 * std::sin(2 * kPi * 1320.0 * f / rate);
    stash_tuning::Tuner *t = stash_tuning::create(kChannels, rate);
    if (t == nullptr) {
        check(false, "stage created");
        return;
    }
    stash_tuning::setFactor(t, static_cast<float>(kFactor));
    const int latency = stash_tuning::latency(t);
    std::vector<double> y(n + 2 * latency, 0.0);
    feed(t, x, 0, n + 2 * latency, y);
    stash_tuning::destroy(t);
    const int guard = rate * 3 / 100;  // 30 ms either side of an edge: the stage's own fade
    const double steady = rmsOf(y, latency + rate / 2, rate);
    const double early = db(rmsOf(y, 0, latency - guard) / steady);
    const double late = db(rmsOf(y, n + latency + guard, latency - guard) / steady);
    std::printf("%d Hz edges: before its latency a fresh stage is at %.1f dB of the music; past its latency of silence a stage holds %.1f dB\n",
                rate, early, late);
    check(early < -40.0, "a fresh stage is silent until its latency (-40 dB)");
    check(late < -40.0, "a stage fed its latency of silence has given the song up (-40 dB)");
}

// A gapless join of two songs with different ratios, driven as FloatDspChain.handOver drives it:
// the first song's stage plays out on silence at its own ratio while a second, fresh stage takes
// the next song from its first frame; the two are added. handOver = false is one stage whose ratio
// is changed at the join, run to show what the checks catch: the first song's last tenth of a
// second is still inside the stage then, and comes out at the next song's ratio.
std::vector<double> join(int rate, const std::vector<double> &x, int at, double first, double second, bool handOver, int &latencyOut) {
    stash_tuning::Tuner *a = stash_tuning::create(kChannels, rate);
    stash_tuning::Tuner *b = handOver ? stash_tuning::create(kChannels, rate) : nullptr;
    if (a == nullptr || (handOver && b == nullptr)) {
        check(false, "stages created");
        latencyOut = 0;
        return {};
    }
    const int latency = stash_tuning::latency(a);
    latencyOut = latency;
    const int n = static_cast<int>(x.size());
    std::vector<double> y(n + latency, 0.0);
    stash_tuning::setFactor(a, static_cast<float>(first));
    feed(a, x, 0, at, y);
    if (handOver) {
        stash_tuning::setFactor(b, static_cast<float>(second));
        const std::vector<double> silence;
        std::vector<double> tail(at + latency, 0.0);
        feed(a, silence, at, latency, tail);  // the first song's last frames, still at its ratio
        for (int f = at; f < at + latency; ++f) y[f] += tail[f];
        feed(b, x, at, n + latency - at, y);
        stash_tuning::destroy(b);
    } else {
        stash_tuning::setFactor(a, static_cast<float>(second));
        feed(a, x, at, n + latency - at, y);
    }
    stash_tuning::destroy(a);
    return y;
}

void checkJoin(int rate) {
    // Song one holds a 1760 Hz note to its last frame, song two starts on 2093 Hz. They sit 40 cents
    // apart in tuning (a song at +20 cents, then one at -20), retuned to 432.
    const double first = kFactor / std::pow(2.0, 20.0 / 1200.0), second = kFactor / std::pow(2.0, -20.0 / 1200.0);
    const double noteOne = 1760.0, noteTwo = 2093.0;
    const int n = rate * 6, at = rate * 3 + 1234;
    std::vector<double> x(n);
    for (int f = 0; f < n; ++f) x[f] = 0.3 * std::sin(2 * kPi * (f < at ? noteOne : noteTwo) * f / rate);
    const int tailLen = rate * 8 / 100;  // the last 80 ms of song one, and the first 80 ms of song two
    const int guard = rate / 200;        // 5 ms clear of the seam itself
    for (bool handOver : {true, false}) {
        int latency = 0;
        const std::vector<double> y = join(rate, x, at, first, second, handOver, latency);
        if (y.empty()) return;
        const int seam = at + latency;
        const double endOfOne = centsApart(toneNear(y, seam - guard - tailLen, tailLen, noteOne * first, rate), noteOne * first);
        const double startOfTwo = centsApart(toneNear(y, seam + guard, tailLen, noteTwo * second, rate), noteTwo * second);
        if (!handOver) check(std::fabs(endOfOne) > 20.0, "(the check itself) one stage retuned at the join bends the first song's end");
        const double steady = rmsOf(y, latency + rate, rate);
        double lowest = 0.0, highest = 0.0;
        const int win = rate / 50;
        for (int w = seam - rate * 3 / 10; w + win <= seam + rate * 3 / 10; w += win / 2) {
            const double level = db(rmsOf(y, w, win) / steady);
            lowest = level < lowest ? level : lowest;
            highest = level > highest ? level : highest;
        }
        std::printf("%d Hz join, %s: song one's last 80 ms %+.2f c off its ratio, song two's first 80 ms %+.2f c off its own; level across the seam %+.2f to %+.2f dB\n",
                    rate, handOver ? "hand-over" : "one stage retuned (for comparison)", endOfOne, startOfTwo, lowest, highest);
        if (!handOver) continue;
        check(static_cast<int>(y.size()) == n + latency, "a join keeps frames out = frames in + latency");
        // Measured: 0.07 and 0.21 cents at the two rates; retuned in one stage the last 80 ms are the whole
        // 40 cents off (at the next song's ratio) and the level dips 3.6 dB.
        check(std::fabs(endOfOne) <= 2.0, "the first song ends at its own ratio (2 cents over its last 80 ms)");
        check(std::fabs(startOfTwo) <= 2.0, "the next song starts at its own ratio (2 cents over its first 80 ms)");
        check(lowest >= -2.0, "no hole at the seam (2 dB)");
        check(highest <= 2.0, "no bump at the seam (2 dB)");
    }
}

double centroid(const std::vector<double> &s) {
    double e = 0, m = 0;
    for (size_t i = 0; i < s.size(); ++i) {
        e += s[i] * s[i];
        m += s[i] * s[i] * static_cast<double>(i);
    }
    return m / e;
}

// First and last frame where the 10 ms RMS envelope is over half its peak.
void edges(const std::vector<double> &s, int rate, int &first, int &last) {
    const int win = rate / 100;
    std::vector<double> env(s.size());
    double acc = 0;
    for (size_t f = 0; f < s.size(); ++f) {
        acc += s[f] * s[f];
        if (f >= static_cast<size_t>(win)) acc -= s[f - win] * s[f - win];
        env[f] = std::sqrt(acc > 0 ? acc / win : 0.0);
    }
    double peak = 0;
    for (double v : env) peak = v > peak ? v : peak;
    first = -1;
    last = -1;
    for (size_t f = 0; f < env.size(); ++f) {
        if (env[f] > peak / 2) {
            if (first < 0) first = static_cast<int>(f);
            last = static_cast<int>(f);
        }
    }
}

// A one-second 440 Hz burst comes out delayed by exactly the latency the stage reports, as long.
void checkTiming(int rate) {
    const int n = rate * 3, on = rate, off = 2 * rate, edge = rate / 100;
    std::vector<double> x(n, 0.0);
    for (int f = on; f < off; ++f) {
        double ramp = 1.0;
        if (f - on < edge) ramp = 0.5 - 0.5 * std::cos(kPi * (f - on) / edge);
        else if (off - f < edge) ramp = 0.5 - 0.5 * std::cos(kPi * (off - f) / edge);
        x[f] = 0.3 * ramp * std::sin(2 * kPi * 440.0 * f / rate);
    }
    int latency = 0;
    const std::vector<double> y = run(rate, x, latency);
    if (y.empty()) return;
    check(static_cast<int>(y.size()) == n + latency, "frames out = frames in + latency");
    const double delayMs = (centroid(y) - centroid(x)) * 1000.0 / rate;
    const double latencyMs = latency * 1000.0 / rate;
    const std::vector<double> aligned(y.begin() + latency, y.end());
    int inFirst, inLast, outFirst, outLast;
    edges(x, rate, inFirst, inLast);
    edges(aligned, rate, outFirst, outLast);
    const double onsetMs = (outFirst - inFirst) * 1000.0 / rate;
    const double spanMs = ((outLast - outFirst) - (inLast - inFirst)) * 1000.0 / rate;
    std::printf("%d Hz burst: delay %.2f ms vs latency %.2f ms; onset %+.2f ms, length %+.2f ms\n",
                rate, delayMs, latencyMs, onsetMs, spanMs);
    check(std::fabs(delayMs - latencyMs) <= kDelayToleranceMs, "burst delayed by the reported latency (1 ms)");
    check(std::fabs(onsetMs) <= kEdgeToleranceMs, "burst onset in place once the latency is removed (5 ms)");
    check(std::fabs(spanMs) <= kEdgeToleranceMs, "burst keeps its length (5 ms)");
}

// NaN or infinite input never poisons the stage: it is read as silence and music carries on.
void checkNonFiniteInput() {
    const int rate = 48000;
    stash_tuning::Tuner *t = stash_tuning::create(kChannels, rate);
    if (t == nullptr) {
        check(false, "stage created");
        return;
    }
    stash_tuning::setFactor(t, static_cast<float>(kFactor));
    stash_tuning::reserve(t, kChunk);
    bool finite = true;
    for (int round = 0; round < 40; ++round) {
        for (int i = 0; i < kChunk * kChannels; ++i) {
            t->in[i] = round == 3 ? std::nanf("") : static_cast<float>(0.3 * std::sin(2 * kPi * 440.0 * (round * kChunk + i / kChannels) / rate));
        }
        stash_tuning::process(t, kChunk);
        for (int i = 0; i < kChunk * kChannels; ++i) finite = finite && stash_tuning::isFiniteBits(t->out[i]);
    }
    check(finite, "output stays finite after a NaN chunk");
    stash_tuning::destroy(t);
}

}  // namespace

int main() {
    for (int rate : {44100, 96000}) {
        checkPitch(rate, {55.0, 82.41, 440.0, 880.0, 1320.0});  // a chord: two bass notes a fourth apart
        checkPitch(rate, {55.0});
        checkPitch(rate, {82.41});
        // A song's own ratio: the reference over what it was recorded at. A song at 445.5 retuned to
        // 432, one at 436 retuned to 444, and one already at the reference (ratio 1, still in the path).
        checkPitch(rate, {110.0, 440.0, 880.0, 1320.0}, 432.0 / 445.5);
        checkPitch(rate, {110.0, 440.0, 880.0, 1320.0}, 444.0 / 436.0);
        checkPitch(rate, {110.0, 440.0, 880.0, 1320.0}, 1.0);
        checkTiming(rate);
        checkEdges(rate);
        checkJoin(rate);
    }
    checkNonFiniteInput();
    std::printf(failures == 0 ? "all checks passed\n" : "%d check(s) failed\n", failures);
    return failures == 0 ? 0 : 1;
}
