#define DR_MP3_IMPLEMENTATION
#define DR_MP3_NO_STDIO
#define DR_FLAC_IMPLEMENTATION
#define DR_FLAC_NO_STDIO
#define DR_WAV_IMPLEMENTATION
#define DR_WAV_NO_STDIO

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Weverything"
#include "../third_party/dr_libs/dr_mp3.h"
#include "../third_party/dr_libs/dr_flac.h"
#include "../third_party/dr_libs/dr_wav.h"
#pragma clang diagnostic pop
