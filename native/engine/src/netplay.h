// netplay.h — keeps the same game running in step on two devices.
//
// Both devices emulate the whole game and only exchange button presses
// (delay-based lockstep). A press is scheduled `delay` frames ahead, which
// gives it time to reach the other side; a frame runs only once the presses
// of both players for exactly that frame are known. Every few seconds both
// sides compare a hash of the game state, so a divergence is noticed and can
// be repaired by sending the host's state again.
//
// This class knows nothing about sockets: outgoing packets are taken with
// take() and incoming ones handed to receive(), both from network threads.
// waitForFrame()/frameDone() belong to the emulation thread.
#pragma once

#include <array>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

namespace romm {

class NetplaySync {
public:
    static constexpr int kPlayers = 2;
    static constexpr int kMaxDelay = 15;
    static constexpr uint32_t kHashInterval = 120;

    enum class Mode { kOff, kHold, kRunning };

    // Stops the game between two frames, e.g. while the state is transferred.
    void hold() {
        std::lock_guard<std::mutex> lock(mutex_);
        mode_ = Mode::kHold;
        ++epoch_;
        outgoing_.clear();
        changed_.notify_all();
    }

    // Both sides call this with the same generation and delay once they hold
    // the identical state.
    void start(int localPlayer, int delay, uint8_t generation) {
        std::lock_guard<std::mutex> lock(mutex_);
        local_ = localPlayer == 1 ? 1 : 0;
        delay_ = delay < 1 ? 1 : (delay > kMaxDelay ? kMaxDelay : delay);
        generation_ = generation;
        frame_ = 0;
        sampled_ = 0;
        desynced_ = false;
        outgoing_.clear();
        hashes_.clear();
        remoteHashes_.clear();
        for (auto& slot : slots_) slot = Slot{};
        // Nobody can have pressed anything for the first `delay` frames yet.
        for (int f = 0; f < delay_; ++f) {
            slots_[f].frame = static_cast<uint32_t>(f);
            slots_[f].known = {true, true};
        }
        mode_ = Mode::kRunning;
        ++epoch_;
        // Presses of the other side may have overtaken our own start.
        for (const auto& early : early_) {
            if (early.generation == generation_) store(1 - local_, early.frame, early.mask);
        }
        early_.clear();
        changed_.notify_all();
    }

    void stop() {
        std::lock_guard<std::mutex> lock(mutex_);
        mode_ = Mode::kOff;
        ++epoch_;
        early_.clear();
        outgoing_.clear();
        changed_.notify_all();
    }

    Mode mode() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return mode_;
    }
    bool desynced() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return desynced_;
    }
    uint32_t frame() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return frame_;
    }

    // Emulation thread: samples the local buttons once for the frame and waits
    // until the other player's buttons arrived. False means "do not run yet".
    bool waitForFrame(uint16_t localButtons, std::chrono::milliseconds timeout) {
        std::unique_lock<std::mutex> lock(mutex_);
        waitedEpoch_ = epoch_;
        if (mode_ == Mode::kOff) return true;
        if (mode_ == Mode::kRunning && sampled_ == frame_) {
            const uint32_t target = frame_ + static_cast<uint32_t>(delay_);
            store(local_, target, localButtons);
            outgoing_.push_back({kInput, generation_, target, localButtons});
            ++sampled_;
            changed_.notify_all();
        }
        changed_.wait_for(lock, timeout, [this] {
            return epoch_ != waitedEpoch_ || (mode_ == Mode::kRunning && ready());
        });
        if (epoch_ != waitedEpoch_ || mode_ != Mode::kRunning || !ready()) return false;
        current_ = slots_[frame_ % kSlots].mask;
        return true;
    }

    // Emulation thread, with the core locked: false when the session was held,
    // restarted or ended after waitForFrame(), so the frame must not run.
    bool stillValid() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return epoch_ == waitedEpoch_;
    }

    // Emulation thread only, valid after waitForFrame() returned true.
    uint16_t buttons(unsigned player) const { return player < kPlayers ? current_[player] : 0; }

    // Emulation thread, after the frame ran. Returns true when the caller
    // should report a state hash through reportHash().
    bool frameDone() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (mode_ != Mode::kRunning) return false;
        ++frame_;
        return frame_ % kHashInterval == 0;
    }

    void reportHash(uint64_t hash) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (mode_ != Mode::kRunning) return;
        outgoing_.push_back({kHash, generation_, frame_, hash});
        remember(hashes_, frame_, hash);
        compare();
        changed_.notify_all();
    }

    // Network thread: waits for packets and returns them ready to send.
    std::vector<uint8_t> take(std::chrono::milliseconds timeout) {
        std::unique_lock<std::mutex> lock(mutex_);
        changed_.wait_for(lock, timeout, [this] { return !outgoing_.empty(); });
        std::vector<uint8_t> bytes;
        while (!outgoing_.empty() && bytes.size() < 1200) {
            const Packet& p = outgoing_.front();
            bytes.push_back(p.type);
            bytes.push_back(p.generation);
            for (int i = 0; i < 4; ++i) bytes.push_back(static_cast<uint8_t>(p.frame >> (8 * i)));
            const int payload = p.type == kInput ? 2 : 8;
            for (int i = 0; i < payload; ++i) {
                bytes.push_back(static_cast<uint8_t>(p.value >> (8 * i)));
            }
            outgoing_.pop_front();
        }
        return bytes;
    }

    // Network thread. Returns false for malformed data.
    bool receive(const uint8_t* data, size_t size) {
        std::lock_guard<std::mutex> lock(mutex_);
        size_t at = 0;
        while (at < size) {
            const uint8_t type = data[at];
            const size_t payload = type == kInput ? 2 : type == kHash ? 8 : 0;
            if (payload == 0 || size - at < 6 + payload) return false;
            const uint8_t generation = data[at + 1];
            uint32_t frame = 0;
            uint64_t value = 0;
            for (int i = 0; i < 4; ++i) frame |= static_cast<uint32_t>(data[at + 2 + i]) << (8 * i);
            for (size_t i = 0; i < payload; ++i) {
                value |= static_cast<uint64_t>(data[at + 6 + i]) << (8 * i);
            }
            at += 6 + payload;
            if (mode_ == Mode::kOff) continue;
            if (mode_ == Mode::kHold || generation != generation_) {
                if (type == kInput && early_.size() < kSlots) {
                    early_.push_back({generation, frame, static_cast<uint16_t>(value)});
                }
                continue;
            }
            if (type == kInput) {
                // The other side can be at most its delay ahead of what we know.
                if (frame - frame_ < kSlots) store(1 - local_, frame, static_cast<uint16_t>(value));
            } else {
                remember(remoteHashes_, frame, value);
                compare();
            }
        }
        changed_.notify_all();
        return true;
    }

private:
    static constexpr uint8_t kInput = 1;
    static constexpr uint8_t kHash = 2;
    static constexpr uint32_t kSlots = 64;

    struct Slot {
        uint32_t frame = UINT32_MAX;
        std::array<bool, kPlayers> known{};
        std::array<uint16_t, kPlayers> mask{};
    };
    struct Packet {
        uint8_t type;
        uint8_t generation;
        uint32_t frame;
        uint64_t value;
    };
    struct Early {
        uint8_t generation;
        uint32_t frame;
        uint16_t mask;
    };
    using Hashes = std::deque<std::pair<uint32_t, uint64_t>>;

    bool ready() const {
        const Slot& slot = slots_[frame_ % kSlots];
        return slot.frame == frame_ && slot.known[0] && slot.known[1];
    }

    void store(int player, uint32_t frame, uint16_t mask) {
        Slot& slot = slots_[frame % kSlots];
        if (slot.frame != frame) {
            slot = Slot{};
            slot.frame = frame;
        }
        slot.known[player] = true;
        slot.mask[player] = mask;
    }

    static void remember(Hashes& list, uint32_t frame, uint64_t hash) {
        list.emplace_back(frame, hash);
        if (list.size() > 8) list.pop_front();
    }

    void compare() {
        for (const auto& mine : hashes_) {
            for (const auto& theirs : remoteHashes_) {
                if (mine.first == theirs.first && mine.second != theirs.second) desynced_ = true;
            }
        }
    }

    mutable std::mutex mutex_;
    std::condition_variable changed_;
    Mode mode_ = Mode::kOff;
    int local_ = 0;
    int delay_ = 4;
    uint8_t generation_ = 0;
    uint32_t epoch_ = 0;
    uint32_t waitedEpoch_ = 0;
    uint32_t frame_ = 0;
    uint32_t sampled_ = 0;
    bool desynced_ = false;
    std::array<Slot, kSlots> slots_{};
    std::array<uint16_t, kPlayers> current_{};
    std::deque<Packet> outgoing_;
    std::deque<Early> early_;
    Hashes hashes_;
    Hashes remoteHashes_;
};

// FNV-1a over 8-byte words: quick enough to hash a whole state on a TV stick.
inline uint64_t netplayHash(const uint8_t* data, size_t size) {
    uint64_t hash = 1469598103934665603ull;
    size_t i = 0;
    for (; i + 8 <= size; i += 8) {
        uint64_t word = 0;
        for (int b = 0; b < 8; ++b) word |= static_cast<uint64_t>(data[i + b]) << (8 * b);
        hash = (hash ^ word) * 1099511628211ull;
        hash ^= hash >> 32;
    }
    for (; i < size; ++i) hash = (hash ^ data[i]) * 1099511628211ull;
    return hash;
}

}  // namespace romm
