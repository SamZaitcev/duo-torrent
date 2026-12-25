#pragma once

#include "picker.h"

#include <cstdio>
#include <unistd.h>

namespace duo {

// App-private, local checkpoint. It stores only received blocks, never requests.
// Restored data goes through the normal piece hash check before publication.
inline bool savePartial(Picker& picker, int fd) {
    auto* out = fdopen(dup(fd), "wb");
    if (!out) return false;
    bool ok = picker.forEachPartial([&](uint32_t index, uint32_t offset, View bytes) {
        uint32_t header[] = {index, offset, uint32_t(bytes.size())};
        return fwrite(header, sizeof(header), 1, out) == 1 &&
               fwrite(bytes.data(), bytes.size(), 1, out) == 1;
    });
    return fclose(out) == 0 && ok;
}

inline void readPartial(Picker& picker, int fd) {
    auto* input = fdopen(dup(fd), "rb");
    if (!input) return;
    uint32_t header[3];
    uint8_t bytes[blockSize];
    for (int i = 0; i < 4096 && fread(header, sizeof(header), 1, input) == 1; ++i) {
        if (header[2] == 0 || header[2] > blockSize ||
            fread(bytes, header[2], 1, input) != 1) break;
        picker.restore(header[0], header[1], View(bytes, header[2]));
    }
    fclose(input);
}
}
