// QuickJS leaf binding. All buffers are owned by argv and borrowed only for this call.
#include "local_step.h"
#include <float.h>
#include <limits.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef __FAST_MATH__
#error "Local alignment requires strict binary64 semantics"
#endif
#if defined(__clang__)
#pragma clang fp contract(off) reassociate(off)
#endif
_Static_assert(sizeof(double) == 8 && DBL_MANT_DIG == 53 && DBL_MAX_EXP == 1024 && FLT_EVAL_METHOD == 0,
               "Requires binary64 arithmetic without excess precision");


enum { COUNT = 1, CONSONANTS = 2, RESTART = 4 };
enum { OPENS = 1, HIT = 2, ENTRY = 4 };
enum { N, LO, BEST, LIMIT, SURAH, MODE, OBS, PLAIN, JUMP, DISTANCE, SURAH_ENTRY, SCALARS };
enum { META, PRICES, SUB, DELTA, COST, ORIGIN, EDITS, MATCH, HITS, PREV,
       NEXT_COST, NEXT_ORIGIN, NEXT_EDITS, NEXT_MATCH, NEXT_HITS, NEXT_PREV, BUFFERS };

// memcpy also works on unaligned/external ArrayBuffers and respects effective types.
static inline double number(const uint8_t *p, size_t i) {
    double x;
    memcpy(&x, p + i * sizeof(x), sizeof(x));
    return x;
}
static inline uint32_t integer(const uint8_t *p, size_t i) {
    uint32_t x;
    memcpy(&x, p + i * sizeof(x), sizeof(x));
    return x;
}
static inline void put_number(uint8_t *p, size_t i, double x) {
    memcpy(p + i * sizeof(x), &x, sizeof(x));
}
static inline void put_integer(uint8_t *p, size_t i, uint32_t x) {
    memcpy(p + i * sizeof(x), &x, sizeof(x));
}

static int advance(const double *a, uint8_t *const *b) {
    const int n = (int)a[N], lo = (int)a[LO], best = (int)a[BEST], mode = (int)a[MODE];
    const uint32_t obs = (uint32_t)a[OBS];
    const double base = number(b[COST], best - lo);
    const int count = mode & COUNT, cons = mode & CONSONANTS;
    int k = 0;
    double min = INFINITY;
    for (int i = 0; i < n; i++) {
        const int from = lo + i - 1;
        const size_t j = 3 * (size_t)i;
        const uint32_t id = integer(b[META], j);
        const uint32_t flags = integer(b[META], j + 1);
        const double entry = flags & ENTRY ? a[SURAH_ENTRY] : 0;
        const double ins = id == obs ? number(b[PRICES], j) :
            integer(b[META], j + 3) == obs ? number(b[PRICES], j + 1) : a[PLAIN];
        double bc = number(b[COST], i) + ins;
        uint32_t bo = integer(b[ORIGIN], i), be = integer(b[EDITS], i) + 1;
        uint32_t bm = count ? integer(b[MATCH], i) : 0;
        uint32_t bq = cons ? integer(b[HITS], i) : 0;
        uint32_t br = cons ? integer(b[PREV], i) : 0;
        if (i > 0) {
            // This recurrence counts raw edits, not fuzzy.alignSubstring's fractional EDIT.
            // An allophone can have zero substitution cost and still be an edit.
            const double s = number(b[SUB], id) + entry;
            const uint32_t edit = id != obs, hit = !edit && (flags & HIT);
            const int opens = flags & OPENS;
            const double diagonal = number(b[COST], i - 1) + s;
            if (diagonal <= bc) {
                bc = diagonal;
                bo = integer(b[ORIGIN], i - 1);
                be = integer(b[EDITS], i - 1) + edit;
                if (count) bm = (opens ? 0 : integer(b[MATCH], i - 1)) + 1 - edit;
                if (cons) {
                    bq = (opens ? 0 : integer(b[HITS], i - 1)) + hit;
                    br = integer(b[opens ? MATCH : PREV], i - 1);
                }
            }
            if (from != best && from < a[LIMIT] && opens) {
                const double crossing = integer(b[META], j + 2) == a[SURAH] ? 0 : a[SURAH_ENTRY];
                const double enter = (mode & RESTART) && !crossing ? 0 : entry;
                // Keep the JS addition order, including +s -entry +enter across a surah boundary.
                const double jump = base + a[JUMP] + abs(from - best) * a[DISTANCE] + s - entry + enter
                                    + (entry ? 0 : crossing);
                if (jump < bc) {
                    bc = jump;
                    bo = (uint32_t)from;
                    be = edit;
                    bm = 1 - edit;
                    bq = hit;
                    br = 0;
                }
            }
            const double del = number(b[NEXT_COST], i - 1) + number(b[PRICES], j + 2) + entry;
            if (del < bc) {
                bc = del;
                bo = integer(b[NEXT_ORIGIN], i - 1);
                be = integer(b[NEXT_EDITS], i - 1) + 1;
                if (count) bm = opens ? 0 : integer(b[NEXT_MATCH], i - 1);
                if (cons) {
                    bq = opens ? 0 : integer(b[NEXT_HITS], i - 1);
                    br = integer(b[opens ? NEXT_MATCH : NEXT_PREV], i - 1);
                }
            }
        }
        put_number(b[NEXT_COST], i, bc);
        put_integer(b[NEXT_ORIGIN], i, bo);
        put_integer(b[NEXT_EDITS], i, be);
        if (count) put_integer(b[NEXT_MATCH], i, bm);
        if (cons) {
            put_integer(b[NEXT_HITS], i, bq);
            put_integer(b[NEXT_PREV], i, br);
        }
        if (!i || bc < min || (bc == min && abs(from - best) < abs(lo + k - best - 1))) {
            k = i;
            min = bc;
        }
    }
    for (int i = 0; i < n; i++) put_number(b[NEXT_COST], i, number(b[NEXT_COST], i) - min);
    put_number(b[DELTA], 0, min - base);
    return k;
}

static JSValue js_local_step(JSContext *ctx, JSValueConst self, int argc, JSValueConst *argv) {
    (void)self;
    if (argc != SCALARS + BUFFERS) return JS_ThrowTypeError(ctx, "localStep: arity");
    double a[SCALARS];
    for (int i = 0; i < SCALARS; i++) {
        if (!JS_IsNumber(argv[i])) return JS_ThrowTypeError(ctx, "localStep: scalar %d", i);
        if (JS_ToFloat64(ctx, &a[i], argv[i])) return JS_EXCEPTION;
        if ((i == N || i == LO || i == BEST || i == MODE || i == OBS) &&
            (!(a[i] >= 0 && a[i] <= INT32_MAX) || (int32_t)a[i] != a[i]))
            return JS_ThrowRangeError(ctx, "localStep: integer %d", i);
    }
    const size_t n = (size_t)a[N];
    const unsigned mode = (unsigned)a[MODE];
    if (!n || n > SIZE_MAX / 24 - 1 || a[LO] + a[N] > INT32_MAX || a[BEST] < a[LO] ||
        a[BEST] >= a[LO] + a[N] || mode > 7 || ((mode & CONSONANTS) && !(mode & COUNT)))
        return JS_ThrowRangeError(ctx, "localStep: window");
    const size_t m = (mode & COUNT) ? 4 * n : 0, q = (mode & CONSONANTS) ? 4 * n : 0;
    size_t bytes[BUFFERS] = {12 * (n + 1), 24 * n, 0, 8, 8*n, 4*n, 4*n, m, q, q, 8*n, 4*n, 4*n, m, q, q};
    uint8_t *b[BUFFERS] = {0};
    for (int i = 0; i < BUFFERS; i++) {
        if (i != SUB && !bytes[i]) continue;
        size_t size;
        b[i] = JS_GetArrayBuffer(ctx, &size, argv[SCALARS + i]);
        if (!b[i]) return JS_EXCEPTION;
        if (i == SUB && size % 8 == 0) bytes[i] = size;
        if (size != bytes[i] || !size) return JS_ThrowRangeError(ctx, "localStep: buffer %d", i);
        for (int j = 0; j < i; j++) {
            if (!b[j]) continue;
            const uintptr_t x = (uintptr_t)b[i], y = (uintptr_t)b[j];
            if (x >= y ? x - y < bytes[j] : y - x < bytes[i])
                return JS_ThrowRangeError(ctx, "localStep: overlapping buffers %d and %d", i, j);
        }
    }
    // No JS calls after validation until all reads and writes finish. No address survives this call.
    for (size_t i = 1; i < n; i++) {
        if (integer(b[META], 3 * i) >= bytes[SUB] / 8)
            return JS_ThrowRangeError(ctx, "localStep: substitution id");
    }
    const int k = advance(a, b);
    return JS_NewInt32(ctx, k);
}

int tilawa_install_local_step(JSContext *ctx, JSValueConst global) {
    JSValue fn = JS_NewCFunction(ctx, js_local_step, "__tilawaLocalStepV1", SCALARS + BUFFERS);
    if (JS_IsException(fn)) return -1;
    return JS_SetPropertyStr(ctx, global, "__tilawaLocalStepV1", fn);
}
