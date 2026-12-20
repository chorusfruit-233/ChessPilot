// Stockfish is GPL-3.0; fetched sources and network provenance: tools/fetch_stockfish.sh.
// These names match src/nnue/network.cpp's UNIVERSAL_BINARY declarations.
#include <cstdint>
#include <sys/mman.h>
#include <unistd.h>

#define INCBIN_SILENCE_BITCODE_WARNING
#include "incbin/incbin.h"
#include "evaluate.h"
INCBIN(EmbeddedNNUE, EvalFileDefaultName);

namespace chesspilot {

// The embedded file is immutable .rodata. After decoding, release only its
// complete pages, preserving both neighbouring symbols and 16 KiB alignment.
// A later EvalFile reload can fault this file-backed range back in normally.
void releaseEmbeddedPages() noexcept {
    const long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) return;
    const auto page = static_cast<std::uintptr_t>(pageSize);
    const auto start = reinterpret_cast<std::uintptr_t>(gEmbeddedNNUEData);
    const auto first = (start + page - 1) / page * page;
    const auto end = (start + gEmbeddedNNUESize) / page * page;
    if (end > first)
        madvise(reinterpret_cast<void*>(first), end - first, MADV_DONTNEED);
}

}  // namespace chesspilot
