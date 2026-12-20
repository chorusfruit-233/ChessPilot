// SPDX-License-Identifier: GPL-3.0-or-later
// Stockfish 19 (src/numa.h) Android specialization, Copyright 2004-2026
// Stockfish developers (see AUTHORS file) and ChessPilot contributors.
#pragma once

#if defined(__ANDROID__)

#include <memory>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "numa.h"
#include "nnue/network.h"

namespace chesspilot {
void releaseEmbeddedPages() noexcept;
}

namespace Stockfish {

// Android does not implement Stockfish's POSIX shared memory backend or
// per-node allocation. The generic fallback builds a shared-memory name for
// the whole network, then copies it into a second local allocation. Keep the
// aligned network that Engine::get_default_network() has already loaded.
// All workers in this process use the same read-only weights.
template <>
class LazyNumaReplicatedSystemWide<Eval::NNUE::Network> final : public NumaReplicatedBase {
    using Network = Eval::NNUE::Network;
    using Status = SystemWideSharedConstantAllocationStatus;
    std::unique_ptr<Network> network;

   public:
    LazyNumaReplicatedSystemWide(NumaReplicationContext& ctx, std::unique_ptr<Network>&& source) :
        NumaReplicatedBase(ctx), network(std::move(source)) {
        chesspilot::releaseEmbeddedPages();
    }

    const Network& operator[](NumaReplicatedAccessToken) const { return *network; }
    const Network& operator*() const { return *network; }
    const Network* operator->() const { return network.get(); }

    std::vector<std::pair<Status, std::optional<std::string>>> get_status_and_errors() const {
        return {{Status::LocalMemory, std::nullopt}};
    }

    // Like the upstream implementation, publish a replacement only after
    // load/save finishes. Normal ChessPilot operation never changes EvalFile.
    template <typename F>
    void modify_and_replicate(F&& apply) {
        auto copy = std::make_unique<Network>(*network);
        std::forward<F>(apply)(*copy);
        network = std::move(copy);
        chesspilot::releaseEmbeddedPages();
    }

    void on_numa_config_changed() override {}
};

}  // namespace Stockfish
#endif
