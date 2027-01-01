/*
 * Ton-Decoder der DNA Engine für Formate, die das Gerät selbst nicht dekodiert (DTS, Dolby TrueHD, auf manchen Geräten
 * auch AC-3/E-AC-3 und MP2): FFmpeg aus der App-eigenen Bibliothek (siehe ci/remux-config.sh), Ausgabe PCM 16 Bit
 * verschachtelt, 1/2/6/8 Kanäle (Mono, Stereo, 5.1, 7.1 wie Android sie spielt).
 *
 * Eingabe sind Pakete aus dem Container (MKV-Block, PES-Inhalt …); wo FFmpeg einen Parser hat, werden sie damit in
 * einzelne Rahmen zerlegt (ein PES-Paket enthält oft mehrere DTS-Rahmen).
 */
#include <limits.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>

#include "dnaaudio.h"

struct DnaAudio {
    AVCodecContext *ctx;
    AVCodecParserContext *parser;
    AVPacket *pkt;
    AVFrame *frame;
    SwrContext *swr;
    int swr_rate;
    int swr_format;
    AVChannelLayout swr_in;
    int out_rate;
    int out_channels;
    uint8_t *out;
    int out_cap;
    int out_len;
    /** Beginn der letzten Ausgabe und Ende des bisher dekodierten Tons (µs), AV_NOPTS_VALUE = unbekannt. */
    int64_t out_time;
    int64_t next_time;
    /** So viel früher (µs) als das Paket beginnt sein Ton, siehe early_us. */
    int64_t early;
};

/** Weiter auseinander als das (µs) liegen Rahmen nur, wenn die Zeit im Strom gesprungen ist (Live: neu verbunden). */
#define JUMP_US 500000

static int far_apart(int64_t a, int64_t b) {
    if (a == AV_NOPTS_VALUE || b == AV_NOPTS_VALUE) return 0;
    return a > b ? a - b > JUMP_US : b - a > JUMP_US;
}

/** So oft darf der Parser hintereinander weder etwas verbrauchen noch etwas liefern (kaputte Daten: keine Endlosschleife). */
#define MAX_IDLE 4

static int out_channels_for(int in) {
    if (in <= 1) return 1;
    if (in == 2) return 2;
    if (in <= 6) return 6;
    return 8;
}

DnaAudio *dna_audio_open(const char *codec_name, int sample_rate, int channels, const uint8_t *extra, int extra_len) {
    const AVCodec *codec = avcodec_find_decoder_by_name(codec_name);
    if (!codec) return NULL;
    DnaAudio *a = calloc(1, sizeof(DnaAudio));
    if (!a) return NULL;
    a->ctx = avcodec_alloc_context3(codec);
    a->pkt = av_packet_alloc();
    a->frame = av_frame_alloc();
    if (!a->ctx || !a->pkt || !a->frame) goto fail;
    if (sample_rate > 0) a->ctx->sample_rate = sample_rate;
    if (channels > 0) av_channel_layout_default(&a->ctx->ch_layout, channels);
    if (extra && extra_len > 0) {
        a->ctx->extradata = av_mallocz(extra_len + AV_INPUT_BUFFER_PADDING_SIZE);
        if (!a->ctx->extradata) goto fail;
        memcpy(a->ctx->extradata, extra, extra_len);
        a->ctx->extradata_size = extra_len;
    }
    // Opus ließ den Anlauf am Anfang weg, ohne es zu sagen: Der Rest trug seine Zeit und kam 6,5 ms zu früh. Er gehört dazu, die Zeiten rechnen mit ihm.
    a->ctx->flags2 |= AV_CODEC_FLAG2_SKIP_MANUAL;
    if (avcodec_open2(a->ctx, codec, NULL) < 0) goto fail;
    // Parser nur, wo ein Paket mehrere Rahmen tragen kann (PES im MPEG-TS, gesammelte TrueHD-Pakete: DTS, AC-3,
    // E-AC-3, MPEG-Audio, TrueHD). FLAC, Opus und Vorbis kommen nur aus MKV/MP4/WebM (ein Rahmen je Paket; der
    // FLAC-Parser hielte dort Rahmen zurück), AAC kommt von der Engine immer roh ohne ADTS-Kopf (ein Rahmen).
    if (codec->id != AV_CODEC_ID_FLAC && codec->id != AV_CODEC_ID_OPUS && codec->id != AV_CODEC_ID_VORBIS &&
        codec->id != AV_CODEC_ID_AAC)
        a->parser = av_parser_init(codec->id);
    a->swr_rate = -1;
    a->swr_format = -1;
    a->out_time = AV_NOPTS_VALUE;
    a->next_time = AV_NOPTS_VALUE;
    return a;
fail:
    dna_audio_close(a);
    return NULL;
}

void dna_audio_close(DnaAudio *a) {
    if (!a) return;
    if (a->parser) av_parser_close(a->parser);
    if (a->swr) swr_free(&a->swr);
    av_channel_layout_uninit(&a->swr_in);
    if (a->ctx) avcodec_free_context(&a->ctx);
    if (a->pkt) av_packet_free(&a->pkt);
    if (a->frame) av_frame_free(&a->frame);
    free(a->out);
    free(a);
}

static int ensure(DnaAudio *a, int more) {
    // Aus einem Paket kommen nie so viele Abtastwerte: Mehr heißt, die Datei ist kaputt.
    if (more < 0 || more > 64 * 1024 * 1024 || a->out_len > 64 * 1024 * 1024) return -1;
    if (a->out_len + more <= a->out_cap) return 0;
    int cap = a->out_cap ? a->out_cap : 64 * 1024;
    while (cap < a->out_len + more) cap *= 2;
    uint8_t *grown = realloc(a->out, cap);
    if (!grown) return -1;
    a->out = grown;
    a->out_cap = cap;
    return 0;
}

/** Einen dekodierten Rahmen in PCM 16 Bit mit Android-Kanalbelegung umrechnen und anhängen. */
static int convert(DnaAudio *a, AVFrame *f) {
    int in_channels = f->ch_layout.nb_channels;
    if (in_channels <= 0 || in_channels > 64 || f->sample_rate <= 0 || f->nb_samples <= 0 || f->format < 0 || f->format >= AV_SAMPLE_FMT_NB) return 0;
    int out_ch = out_channels_for(in_channels);
    if (!a->swr || a->swr_rate != f->sample_rate || a->swr_format != f->format ||
        av_channel_layout_compare(&a->swr_in, &f->ch_layout) != 0 || a->out_channels != out_ch) {
        if (a->swr) swr_free(&a->swr);
        AVChannelLayout out_layout;
        av_channel_layout_default(&out_layout, out_ch);
        AVChannelLayout in_layout;
        if (f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&in_layout, in_channels);
        else av_channel_layout_copy(&in_layout, &f->ch_layout);
        int r = swr_alloc_set_opts2(&a->swr, &out_layout, AV_SAMPLE_FMT_S16, f->sample_rate, &in_layout, f->format, f->sample_rate, 0, NULL);
        av_channel_layout_uninit(&out_layout);
        if (r < 0 || swr_init(a->swr) < 0) {
            av_channel_layout_uninit(&in_layout);
            if (a->swr) swr_free(&a->swr);
            return -1;
        }
        av_channel_layout_uninit(&a->swr_in);
        av_channel_layout_copy(&a->swr_in, &f->ch_layout);
        av_channel_layout_uninit(&in_layout);
        a->swr_rate = f->sample_rate;
        a->swr_format = f->format;
        a->out_rate = f->sample_rate;
        a->out_channels = out_ch;
    }
    int max_samples = swr_get_out_samples(a->swr, f->nb_samples);
    if (max_samples <= 0) return 0;
    int bytes = max_samples * out_ch * 2;
    if (ensure(a, bytes) < 0) return -1;
    uint8_t *dst = a->out + a->out_len;
    int done = swr_convert(a->swr, &dst, max_samples, (const uint8_t **)f->extended_data, f->nb_samples);
    if (done < 0) return -1;
    a->out_len += done * out_ch * 2;
    return 0;
}

/*
 * HE-AAC baut die Höhen aus den Tiefen nach, und das braucht Vorlauf: Der Ton kommt 962 Werte später heraus, als sein Paket sagt. Nach der Norm
 * (ISO 14496-3) rechnet das der Decoder heraus, Androids eigener tut es. FFmpeg nicht: Bis 0.80.5 lag der Ton dadurch fest 20 ms hinter dem Bild, bei
 * 32 kHz 30 ms – unter Windows bei jedem Sender mit HE-AAC. Ohne Verdoppeln der Abtastrate ist es halb so viel.
 */
static int64_t early_us(const DnaAudio *a, const AVFrame *f) {
    if (a->ctx->codec_id != AV_CODEC_ID_AAC || f->sample_rate <= 0) return 0;
    if (f->nb_samples > 1024) return av_rescale(962, 1000000, f->sample_rate);
    if (a->ctx->profile == FF_PROFILE_AAC_HE || a->ctx->profile == FF_PROFILE_AAC_HE_V2) return av_rescale(481, 1000000, f->sample_rate);
    return 0;
}

/** time_us: Beginn dieses Rahmens, AV_NOPTS_VALUE = schließt an den vorigen an. */
static void decode_packet(DnaAudio *a, uint8_t *data, int size, int64_t time_us) {
    if (time_us != AV_NOPTS_VALUE) {
        // Der Rahmen davor stammt von vor einem Zeitsprung: Zusammen bekämen beide dieselbe Zeit.
        if (far_apart(time_us, a->next_time)) a->out_len = 0;
        a->next_time = time_us;
    }
    a->pkt->data = data;
    a->pkt->size = size;
    if (avcodec_send_packet(a->ctx, a->pkt) < 0) {
        // Kaputter Rahmen: auslassen, der nächste geht wieder.
        return;
    }
    while (avcodec_receive_frame(a->ctx, a->frame) == 0) {
        int before = a->out_len;
        convert(a, a->frame);
        a->early = early_us(a, a->frame);
        if (before == 0 && a->out_len > 0) a->out_time = a->next_time == AV_NOPTS_VALUE ? AV_NOPTS_VALUE : a->next_time - a->early;
        if (a->next_time != AV_NOPTS_VALUE && a->frame->sample_rate > 0)
            a->next_time += av_rescale(a->frame->nb_samples, 1000000, a->frame->sample_rate);
        av_frame_unref(a->frame);
    }
}

/*
 * Der Parser gibt einen Rahmen in AC-3, E-AC-3 und DTS erst heraus, wenn er den Anfang des nächsten sieht: Mit einem Paket kommt der Ton
 * des Pakets davor. Bis 0.80.5 trug er die Zeit des neuen Pakets, das Bild lief dem Ton dadurch fest um einen Rahmen voraus (32 ms bei
 * Dolby). Deshalb geht die Zeit mit durch den Parser, und jede Ausgabe nennt ihre eigene (dna_audio_time).
 */
int dna_audio_decode(DnaAudio *a, const uint8_t *data, int len, int64_t time_us) {
    if (!a) return -1;
    a->out_len = 0;
    a->out_time = time_us;
    if (!data || len <= 0 || len > INT_MAX - AV_INPUT_BUFFER_PADDING_SIZE) return 0;
    // FFmpeg liest bis zu AV_INPUT_BUFFER_PADDING_SIZE über das Ende hinaus: mit Polster kopieren. Auch für den Parser: Er
    // hängt den Rest eines Rahmens samt Polster an – große Java-Felder liegen auf 32-Bit-Geräten in einem eigenen
    // Speicherbereich, der direkt dahinter enden kann (Absturz).
    uint8_t *copy = av_malloc(len + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!copy) return -1;
    memcpy(copy, data, len);
    memset(copy + len, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    if (!a->parser) {
        decode_packet(a, copy, len, time_us);
        av_free(copy);
        return a->out_len;
    }
    const uint8_t *in = copy;
    int left = len;
    // Findet der Parser den Anfang eines Rahmens, meldet er mitunter „0 Bytes verbraucht, nichts fertig“ und liefert erst beim nächsten
    // Aufruf (TrueHD, wenn die Daten genau mit dem Rahmen beginnen). Bis 0.80.5 galt das als Ende, der Rest fiel weg: Einzelne Pakete
    // blieben ganz stumm, gesammelte verloren nach jedem Spulen den Anfang.
    int idle = 0;
    int64_t packet_time = time_us;
    while (left > 0) {
        uint8_t *frame = NULL;
        int frame_size = 0;
        int used = av_parser_parse2(a->parser, a->ctx, &frame, &frame_size, in, left, time_us, AV_NOPTS_VALUE, 0);
        if (used < 0) break;
        // Die Zeit gilt für den ersten Rahmen, der in diesem Paket beginnt.
        time_us = AV_NOPTS_VALUE;
        in += used;
        left -= used;
        if (frame_size > 0) decode_packet(a, frame, frame_size, a->parser->pts);
        idle = used == 0 && frame_size == 0 ? idle + 1 : 0;
        if (idle > MAX_IDLE) break;
    }
    av_free(copy);
    // Nur der zurückgehaltene Rahmen von vor dem Sprung: Seine Zeit gibt es nicht mehr.
    if (far_apart(a->out_time, packet_time)) a->out_len = 0;
    return a->out_len;
}

const uint8_t *dna_audio_output(DnaAudio *a) { return a ? a->out : NULL; }
int64_t dna_audio_time(DnaAudio *a) { return a ? a->out_time : AV_NOPTS_VALUE; }
int64_t dna_audio_early(DnaAudio *a) { return a ? a->early : 0; }
int dna_audio_rate(DnaAudio *a) { return a ? a->out_rate : 0; }
int dna_audio_channels(DnaAudio *a) { return a ? a->out_channels : 0; }
