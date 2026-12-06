// JNI cho SVT-AV1: nhận khung RGBA (từ ImageReader), đổi sang I420 BT.709, mã hoá AV1, trả gói nén.
// Cùng bộ hàm với aomjni.c (nCreate/nAv1C/nEncode/nFlush/nNext/nFree/nError/nDestroy) để Java dùng chung một codec.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include "EbSvtAv1Enc.h"

typedef struct Pkt { struct Pkt *next; int64_t pts; int key; size_t sz; uint8_t *data; } Pkt;

typedef struct {
  EbComponentType *enc;
  EbSvtAv1EncConfiguration cfg;
  EbBufferHeaderType in;
  EbSvtIOFormat io;
  uint8_t *y, *u, *v;           // I420 8-bit, stride = chiều rộng
  int w, h, ok, inited, lowDelay, eos;
  int64_t *ptsUs; size_t nIn, ptsCap;   // SVT trả lại pts = số thứ tự khung; bảng này đổi về micro giây
  int64_t frameDurUs;
  Pkt *head, *tail;
  char err[160];
} Ctx;

static void seterr(Ctx *c, const char *what, int code) { snprintf(c->err, sizeof c->err, "%s (0x%x)", what, (unsigned)code); }

static void push_pkt(Ctx *c, const EbBufferHeaderType *p) {
  if (!p->n_filled_len) return;
  Pkt *n = (Pkt *)calloc(1, sizeof(Pkt));
  if (!n) return;
  n->data = (uint8_t *)malloc(p->n_filled_len);
  if (!n->data) { free(n); return; }
  memcpy(n->data, p->p_buffer, p->n_filled_len);
  n->sz = p->n_filled_len;
  int64_t idx = p->pts;
  n->pts = (idx >= 0 && (size_t)idx < c->nIn) ? c->ptsUs[idx] : idx * c->frameDurUs;
  n->key = (p->pic_type == EB_AV1_KEY_PICTURE) ? 1 : 0;
  if (c->tail) c->tail->next = n; else c->head = n;
  c->tail = n;
}

// Lấy các gói đang sẵn có. block=1: chờ cho tới khi gặp gói EOS (dùng khi flush). Trả số gói, hoặc -1 nếu lỗi.
static int drain(Ctx *c, int block) {
  int n = 0;
  for (;;) {
    EbBufferHeaderType *p = NULL;
    EbErrorType r = svt_av1_enc_get_packet(c->enc, &p, (uint8_t)block);
    if (r == EB_ErrorMax) { seterr(c, "svt_av1_enc_get_packet", (int)r); return -1; }
    if (r == EB_NoErrorEmptyQueue || !p) break;
    int eos = (p->flags & EB_BUFFERFLAG_EOS) != 0;
    if (p->n_filled_len) { push_pkt(c, p); n++; }
    svt_av1_enc_release_out_buffer(&p);
    if (eos) { c->eos = 1; break; }
  }
  return n;
}

// RGBA (R,G,B,A byte order) -> I420, BT.709 giới hạn dải (16-235)
static void rgba_to_i420(const uint8_t *src, int stride, Ctx *c) {
  int w = c->w, h = c->h;
  uint8_t *Y = c->y, *U = c->u, *V = c->v;
  int cw = (w + 1) >> 1, ch = (h + 1) >> 1;
  for (int y = 0; y < h; y++) {
    const uint8_t *s = src + (size_t)y * stride; uint8_t *d = Y + (size_t)y * w;
    for (int x = 0; x < w; x++, s += 4) d[x] = (uint8_t)(((47 * s[0] + 157 * s[1] + 16 * s[2] + 128) >> 8) + 16);
  }
  for (int cy = 0; cy < ch; cy++) {
    int y0 = cy * 2, y1 = (y0 + 1 < h) ? y0 + 1 : y0;
    const uint8_t *r0 = src + (size_t)y0 * stride, *r1 = src + (size_t)y1 * stride;
    uint8_t *du = U + (size_t)cy * cw, *dv = V + (size_t)cy * cw;
    for (int cx = 0; cx < cw; cx++) {
      int x0 = cx * 2, x1 = (x0 + 1 < w) ? x0 + 1 : x0;
      const uint8_t *a = r0 + x0 * 4, *b = r0 + x1 * 4, *q = r1 + x0 * 4, *e = r1 + x1 * 4;
      int R = (a[0] + b[0] + q[0] + e[0] + 2) >> 2, G = (a[1] + b[1] + q[1] + e[1] + 2) >> 2, B = (a[2] + b[2] + q[2] + e[2] + 2) >> 2;
      int u = ((-26 * R - 86 * G + 112 * B + 128) >> 8) + 128, v = ((112 * R - 102 * G - 10 * B + 128) >> 8) + 128;
      du[cx] = (uint8_t)(u < 0 ? 0 : u > 255 ? 255 : u);
      dv[cx] = (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v);
    }
  }
}

static void destroy(Ctx *c) {
  if (!c) return;
  Pkt *p = c->head; while (p) { Pkt *n = p->next; free(p->data); free(p); p = n; }
  if (c->enc) { if (c->inited) svt_av1_enc_deinit(c->enc); svt_av1_enc_deinit_handle(c->enc); }
  free(c->y); free(c->u); free(c->v); free(c->ptsUs); free(c);
}

// fast=1: RTC + CBR + low-delay (preset >= 10). fast=0: random access; cqLevel>0 -> CRF có trần bitrate, ngược lại VBR.
JNIEXPORT jlong JNICALL Java_com_alex_videoconv_SvtNative_nCreate(JNIEnv *env, jclass cls, jint w, jint h,
    jint fpsNum, jint fpsDen, jint bitrateKbps, jint preset, jint threads, jboolean fast, jint cqLevel) {
  Ctx *c = (Ctx *)calloc(1, sizeof(Ctx));
  if (!c) return 0;
  c->w = w; c->h = h;
  c->frameDurUs = fpsNum > 0 ? (int64_t)(1000000.0 * fpsDen / fpsNum) : 33333;
  EbErrorType r = svt_av1_enc_init_handle(&c->enc, &c->cfg);
  if (r != EB_ErrorNone || !c->enc) { c->enc = NULL; destroy(c); return 0; }
  EbSvtAv1EncConfiguration *g = &c->cfg;
  g->source_width = (uint32_t)w; g->source_height = (uint32_t)h;
  g->frame_rate_numerator = (uint32_t)(fpsNum > 0 ? fpsNum : 30000);
  g->frame_rate_denominator = (uint32_t)(fpsDen > 0 ? fpsDen : 1000);
  g->encoder_bit_depth = 8;
  g->encoder_color_format = EB_YUV420;
  g->enc_mode = (int8_t)preset;
  g->color_primaries = (EbColorPrimaries)1;                  // BT.709
  g->transfer_characteristics = (EbTransferCharacteristics)1;
  g->matrix_coefficients = (EbMatrixCoefficients)1;
  g->color_range = (EbColorRange)0;                          // limited
  int lp = (threads + 1) / 2; if (lp < 1) lp = 1; if (lp > 4) lp = 4;   // mức song song, không phải số luồng
  int useCrf = (!fast && cqLevel > 0);
  if (useCrf && lp > 3) lp = 3;                                          // CRF từ mức 4 ngốn RAM rất nhiều
  g->level_of_parallelism = (uint32_t)lp;
  if (fast) {
    c->lowDelay = 1;
    g->pred_structure = LOW_DELAY;
    g->rtc = 1;
    g->rate_control_mode = SVT_AV1_RC_MODE_CBR;
    g->target_bit_rate = (uint32_t)bitrateKbps * 1000u;
  } else if (useCrf) {
    g->pred_structure = RANDOM_ACCESS;
    g->rate_control_mode = SVT_AV1_RC_MODE_CQP_OR_CRF;
    char buf[16]; snprintf(buf, sizeof buf, "%d", cqLevel);
    svt_av1_enc_parse_parameter(g, "crf", buf);                           // CRF, bitrate chỉ là mức trần
    g->max_bit_rate = (uint32_t)bitrateKbps * 1000u;
  } else {
    g->pred_structure = RANDOM_ACCESS;
    g->rate_control_mode = SVT_AV1_RC_MODE_VBR;
    g->target_bit_rate = (uint32_t)bitrateKbps * 1000u;
  }
  r = svt_av1_enc_set_parameter(c->enc, g);
  if (r != EB_ErrorNone) { destroy(c); return 0; }
  r = svt_av1_enc_init(c->enc);
  if (r != EB_ErrorNone) { destroy(c); return 0; }
  c->inited = 1;
  size_t cw = (size_t)(w + 1) >> 1, ch = (size_t)(h + 1) >> 1;
  c->y = (uint8_t *)malloc((size_t)w * h); c->u = (uint8_t *)malloc(cw * ch); c->v = (uint8_t *)malloc(cw * ch);
  if (!c->y || !c->u || !c->v) { destroy(c); return 0; }
  c->io.luma = c->y; c->io.cb = c->u; c->io.cr = c->v;
  c->io.y_stride = (uint32_t)w; c->io.cb_stride = (uint32_t)cw; c->io.cr_stride = (uint32_t)cw;
  c->in.size = sizeof(EbBufferHeaderType);
  c->in.p_buffer = (uint8_t *)&c->io;
  c->in.n_filled_len = (uint32_t)((size_t)w * h + 2 * cw * ch);
  c->in.n_alloc_len = c->in.n_filled_len;
  c->ok = 1;
  return (jlong)(intptr_t)c;
}

// Trả về av1C (4 byte + sequence header OBU) để ghi vào MP4
JNIEXPORT jbyteArray JNICALL Java_com_alex_videoconv_SvtNative_nAv1C(JNIEnv *env, jclass cls, jlong h) {
  Ctx *c = (Ctx *)(intptr_t)h;
  EbBufferHeaderType *hd = NULL;
  if (svt_av1_enc_stream_header(c->enc, &hd) != EB_ErrorNone || !hd) return NULL;
  jbyteArray out = NULL;
  const uint8_t *buf = hd->p_buffer; size_t total = hd->n_filled_len, pos = 0;
  // duyệt các OBU, lấy OBU loại 1 (sequence header), bỏ temporal delimiter nếu có
  while (pos < total) {
    uint8_t hb = buf[pos]; int type = (hb >> 3) & 15, ext = (hb >> 2) & 1, hasSize = (hb >> 1) & 1;
    size_t q = pos + 1 + (ext ? 1 : 0), payload = 0;
    if (!hasSize) { payload = total - q; }
    else { int sh = 0; while (q < total) { uint8_t b = buf[q++]; payload |= (size_t)(b & 0x7f) << sh; sh += 7; if (!(b & 0x80)) break; } }
    if (q + payload > total) break;
    if (type == 1 && hasSize) {
      const uint8_t *o = buf + pos; size_t n = (q - pos) + payload; size_t p = q - pos;   // p: đầu payload trong o
      int level = 8, tier = 0;                                    // mặc định level 4.0
      if (p + 3 < n) {
        uint32_t bits = 0; int have = 0; size_t k = p;
        #define NEED(k_) while (have < (k_) && k < n) { bits = (bits << 8) | o[k++]; have += 8; }
        #define GET(k_) ({ NEED(k_) int v = (int)((bits >> (have - (k_))) & ((1u << (k_)) - 1)); have -= (k_); v; })
        GET(3); GET(1); int reduced = GET(1);
        if (reduced) { level = GET(5); }
        else if (GET(1) == 0) { GET(1); GET(5); GET(12); level = GET(5); if (level > 7) tier = GET(1); }
      }
      int prof0 = (o[p] >> 5) & 7;
      uint8_t head[4] = { 0x81, (uint8_t)((prof0 << 5) | (level & 31)), (uint8_t)((tier << 7) | 0x0C), 0 };
      out = (*env)->NewByteArray(env, (jsize)(4 + n));
      if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, 4, (jbyte *)head);
        (*env)->SetByteArrayRegion(env, out, 4, (jsize)n, (const jbyte *)o);
      }
      break;
    }
    pos = q + payload;
  }
  svt_av1_enc_stream_header_release(hd);
  return out;
}

// Trả về số gói đã sẵn sàng, hoặc -1 nếu lỗi
JNIEXPORT jint JNICALL Java_com_alex_videoconv_SvtNative_nEncode(JNIEnv *env, jclass cls, jlong h,
    jobject rgba, jint rowStride, jlong ptsUs, jboolean key) {
  Ctx *c = (Ctx *)(intptr_t)h;
  const uint8_t *src = (const uint8_t *)(*env)->GetDirectBufferAddress(env, rgba);
  if (!src) { snprintf(c->err, sizeof c->err, "buffer không phải direct"); return -1; }
  rgba_to_i420(src, rowStride, c);
  if (c->nIn >= c->ptsCap) {
    size_t nc = c->ptsCap ? c->ptsCap * 2 : 4096;
    int64_t *np = (int64_t *)realloc(c->ptsUs, nc * sizeof(int64_t));
    if (!np) { snprintf(c->err, sizeof c->err, "hết bộ nhớ"); return -1; }
    c->ptsUs = np; c->ptsCap = nc;
  }
  c->ptsUs[c->nIn] = ptsUs;
  c->in.pts = (int64_t)c->nIn; c->in.dts = c->in.pts;
  c->in.flags = 0; c->in.p_app_private = NULL; c->in.metadata = NULL; c->in.qp = 0;
  c->in.pic_type = key ? EB_AV1_KEY_PICTURE : EB_AV1_INVALID_PICTURE;
  c->nIn++;
  EbErrorType r = svt_av1_enc_send_picture(c->enc, &c->in);
  if (r != EB_ErrorNone && r != EB_NoErrorFrameSkipped) { seterr(c, "svt_av1_enc_send_picture", (int)r); return -1; }
  // low-delay: get_packet chặn tới khi có gói của đúng khung vừa gửi; random access: không chặn
  return drain(c, 0);
}

JNIEXPORT jint JNICALL Java_com_alex_videoconv_SvtNative_nFlush(JNIEnv *env, jclass cls, jlong h) {
  Ctx *c = (Ctx *)(intptr_t)h;
  EbBufferHeaderType eos; memset(&eos, 0, sizeof eos);
  eos.size = sizeof eos; eos.flags = EB_BUFFERFLAG_EOS; eos.pic_type = EB_AV1_INVALID_PICTURE;
  EbErrorType r = svt_av1_enc_send_picture(c->enc, &eos);
  if (r != EB_ErrorNone && r != EB_NoErrorFrameSkipped) { seterr(c, "flush", (int)r); return -1; }
  int total = 0;
  while (!c->eos) { int n = drain(c, 1); if (n < 0) return -1; total += n; if (n == 0 && !c->eos) break; }
  return total;
}

// Lấy 1 gói dưới dạng direct ByteBuffer bọc thẳng vùng malloc (không copy). meta[0]=pts, meta[1]=key.
// Bên Java phải gọi nFree(buf) đúng 1 lần. Trả null nếu hết.
JNIEXPORT jobject JNICALL Java_com_alex_videoconv_SvtNative_nNext(JNIEnv *env, jclass cls, jlong h, jlongArray meta) {
  Ctx *c = (Ctx *)(intptr_t)h; Pkt *p = c->head;
  if (!p) return NULL;
  c->head = p->next; if (!c->head) c->tail = NULL;
  jobject buf = (*env)->NewDirectByteBuffer(env, p->data, (jlong)p->sz);
  if (!buf) { free(p->data); free(p); return NULL; }
  jlong m[2] = { (jlong)p->pts, (jlong)p->key };
  (*env)->SetLongArrayRegion(env, meta, 0, 2, m);
  free(p);                         // chỉ giải phóng vỏ Pkt, p->data thuộc về ByteBuffer
  return buf;
}

JNIEXPORT void JNICALL Java_com_alex_videoconv_SvtNative_nFree(JNIEnv *env, jclass cls, jobject buf) {
  void *a = buf ? (*env)->GetDirectBufferAddress(env, buf) : NULL;
  if (a) free(a);
}

JNIEXPORT jstring JNICALL Java_com_alex_videoconv_SvtNative_nError(JNIEnv *env, jclass cls, jlong h) {
  return (*env)->NewStringUTF(env, ((Ctx *)(intptr_t)h)->err);
}

JNIEXPORT void JNICALL Java_com_alex_videoconv_SvtNative_nDestroy(JNIEnv *env, jclass cls, jlong h) {
  destroy((Ctx *)(intptr_t)h);
}
