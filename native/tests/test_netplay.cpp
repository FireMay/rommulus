#include "netplay.h"
#include "romm_test.h"

#include <chrono>
#include <cstdint>
#include <vector>

namespace {
using romm::NetplaySync;
using std::chrono::milliseconds;

void deliver(NetplaySync& from, NetplaySync& to) {
    const auto bytes = from.take(milliseconds(0));
    if (!bytes.empty()) CHECK(to.receive(bytes.data(), bytes.size()));
}

void testBothSidesSeeTheSameButtonsOnTheSameFrame() {
    NetplaySync host, guest;
    host.start(0, 3, 1);
    guest.start(1, 3, 1);
    std::vector<uint32_t> hostSaw, guestSaw;
    uint32_t h = 0, g = 0;
    for (int step = 0; h < 400 || g < 400; ++step) {
        CHECK(step < 100000);
        if (step > 100000) return;
        // Uneven speed and late delivery must not change what is played.
        if (step % 3 != 0 && h < 400 && host.waitForFrame(static_cast<uint16_t>(h * 7), milliseconds(0))) {
            hostSaw.push_back(host.buttons(0) | (host.buttons(1) << 16));
            host.frameDone();
            ++h;
        }
        if (step % 2 == 0 && g < 400 && guest.waitForFrame(static_cast<uint16_t>(g * 13), milliseconds(0))) {
            guestSaw.push_back(guest.buttons(0) | (guest.buttons(1) << 16));
            guest.frameDone();
            ++g;
        }
        if (step % 5 == 0) deliver(host, guest);
        if (step % 4 == 0) deliver(guest, host);
    }
    CHECK(hostSaw == guestSaw);
    CHECK(hostSaw[0] == 0);
    CHECK((hostSaw[10] & 0xFFFF) == (7 * 7));
    CHECK((hostSaw[10] >> 16) == (7 * 13));
}

void testWaitsForTheOtherPlayer() {
    NetplaySync host;
    host.start(0, 2, 1);
    CHECK(host.waitForFrame(1, milliseconds(0)));
    host.frameDone();
    CHECK(host.waitForFrame(1, milliseconds(0)));
    host.frameDone();
    CHECK(!host.waitForFrame(1, milliseconds(0)));
    host.stop();
    CHECK(host.waitForFrame(1, milliseconds(0)));
}

void testHoldStopsAndEarlyPacketsSurviveTheRestart() {
    NetplaySync host, guest;
    host.start(0, 1, 1);
    guest.start(1, 1, 1);
    guest.hold();
    CHECK(!guest.waitForFrame(0, milliseconds(0)));
    host.start(0, 1, 2);
    CHECK(host.waitForFrame(5, milliseconds(0)));
    deliver(host, guest);  // arrives before the guest restarted
    guest.start(1, 1, 2);
    CHECK(guest.waitForFrame(0, milliseconds(0)));
    guest.frameDone();
    CHECK(guest.waitForFrame(0, milliseconds(0)));
    CHECK(guest.buttons(0) == 5);
}

void testDetectsDivergence() {
    NetplaySync host, guest;
    host.start(0, 1, 1);
    guest.start(1, 1, 1);
    host.reportHash(1);
    guest.reportHash(1);
    deliver(host, guest);
    deliver(guest, host);
    CHECK(!host.desynced());
    CHECK(!guest.desynced());
    host.start(0, 1, 2);
    guest.start(1, 1, 2);
    host.reportHash(1);
    guest.reportHash(2);
    deliver(host, guest);
    deliver(guest, host);
    CHECK(host.desynced());
    CHECK(guest.desynced());
}

void testRejectsGarbage() {
    NetplaySync host;
    host.start(0, 1, 1);
    const uint8_t unknown[] = {9, 0, 0, 0, 0, 0, 0, 0};
    const uint8_t cut[] = {1, 1, 0, 0};
    CHECK(!host.receive(unknown, sizeof(unknown)));
    CHECK(!host.receive(cut, sizeof(cut)));
    const uint8_t farAhead[] = {1, 1, 0xFF, 0xFF, 0xFF, 0x7F, 1, 0};
    CHECK(host.receive(farAhead, sizeof(farAhead)));
    CHECK(host.waitForFrame(0, milliseconds(0)));
}
}  // namespace

int main() {
    testBothSidesSeeTheSameButtonsOnTheSameFrame();
    testWaitsForTheOtherPlayer();
    testHoldStopsAndEarlyPacketsSurviveTheRestart();
    testDetectsDivergence();
    testRejectsGarbage();
    return rommtest::finish("test_netplay");
}
