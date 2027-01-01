/*
 * Liegt AAC auf die Millisekunde dort, wo es hingehört? In den Testfilmen (app/src/test/resources/dna/aac_*.mkv, mit dem Encoder von Fraunhofer
 * erzeugt, den auch Android hat) ist jede halbe Sekunde ein 60 ms kurzer Ton, Mitte bei 0,25 s + 0,5 s · n + Vorlauf des Encoders (ohne den des
 * Decoders, den dieser nach der Norm selbst herausrechnet). HE-AAC lag bis 0.80.5 um 20 bis 30 ms daneben.
 * Aufruf: aac_test <datei> <Vorlauf des Encoders in Werten>
 */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

#include <libavformat/avformat.h>
#include <libavutil/mem.h>

#include "dnaaudio.h"

static int f_read(void *opaque, uint8_t *buf, int size) {
    size_t n = fread(buf, 1, size, (FILE *)opaque);
    return n > 0 ? (int)n : AVERROR_EOF;
}

#define TONES 5

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    FILE *in = fopen(argv[1], "rb");
    if (!in) return 1;
    AVIOContext *io = avio_alloc_context(av_malloc(65536), 65536, 0, in, f_read, NULL, NULL);
    AVFormatContext *fmt = avformat_alloc_context();
    fmt->pb = io;
    if (avformat_open_input(&fmt, NULL, NULL, NULL) < 0 || avformat_find_stream_info(fmt, NULL) < 0) return 1;
    AVStream *st = fmt->streams[0];
    DnaAudio *a = dna_audio_open("aac", st->codecpar->sample_rate, st->codecpar->ch_layout.nb_channels, st->codecpar->extradata, st->codecpar->extradata_size);
    AVPacket *pkt = av_packet_alloc();
    double sum[TONES] = {0}, at[TONES] = {0};
    int count = 0;
    while (a && av_read_frame(fmt, pkt) >= 0) {
        int64_t us = av_rescale_q(pkt->pts, st->time_base, (AVRational){1, 1000000});
        // MKV rundet auf Millisekunden, die Pakete schließen lückenlos an.
        int n = dna_audio_decode(a, pkt->data, pkt->size, us);
        int rate = dna_audio_rate(a), channels = dna_audio_channels(a);
        const int16_t *pcm = (const int16_t *)dna_audio_output(a);
        for (int i = 0; n > 0 && i < n / 2 / channels; i++) {
            double t = dna_audio_time(a) / 1e6 + (double)i / rate, x = pcm[i * channels];
            double place = (t - atof(argv[2]) / rate) / 0.5;
            int tone = (int)floor(place);
            if (tone < 0 || tone >= TONES) continue;
            sum[tone] += x * x;
            at[tone] += x * x * (place - tone - 0.5) * 500;
        }
        count++;
        av_packet_unref(pkt);
    }
    double worst = 0;
    for (int i = 0; i < TONES; i++) {
        double off = sum[i] > 0 ? at[i] / sum[i] : 1e9;
        if (fabs(off) > fabs(worst)) worst = off;
    }
    printf("%s: %d Pakete, %d Hz, %d Kanäle, Ton höchstens %.2f ms daneben\n", argv[1], count, a ? dna_audio_rate(a) : 0, a ? dna_audio_channels(a) : 0, worst);
    dna_audio_close(a);
    av_packet_free(&pkt);
    avformat_close_input(&fmt);
    return fabs(worst) < 1 ? 0 : 1;
}
