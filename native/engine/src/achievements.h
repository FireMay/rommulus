// achievements.h — RetroAchievements for a running session.
//
// Wraps rcheevos' rc_client. It never touches the network itself: requests
// are queued for the app (takeRequest/respond) and so are the messages for
// the player (takeEvent). Always softcore, because this app offers states,
// handover and co-op, none of which hardcore mode permits.
#pragma once

#include "emulation_session.h"

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "rc_client.h"
#include "rc_libretro.h"

namespace romm {

class Achievements {
public:
    struct Request {
        uint32_t id;
        std::string url;
        std::string post;
        std::string contentType;
    };

    explicit Achievements(EmulationSession& session);
    ~Achievements();

    // Logs in with the stored token, then identifies the game file.
    void start(const std::string& user, const std::string& token, const std::string& gamePath);

    // Emulation thread, once per frame.
    void frame();
    // While paused: lets pending unlocks be retried.
    void idle();
    // After a state was loaded: forget half-finished progress.
    void stateLoaded();

    bool takeRequest(std::chrono::milliseconds timeout, Request& out);
    void respond(uint32_t id, int status, const std::string& body);

    // Fields separated by 0x1F: "unlocked", title, description, points,
    // badge URL | "loaded", title, unlocked, total | "none" | "login" |
    // "offline" | "completed", title. Empty when nothing happened.
    std::string takeEvent();

    // One achievement per line, fields separated by 0x1F:
    // unlocked(0/1), title, description, points, measured progress, badge URL.
    std::string list();

    std::string userAgentClause();

private:
    struct Pending {
        rc_client_server_callback_t callback;
        void* data;
    };

    static uint32_t readMemory(uint32_t address, uint8_t* buffer, uint32_t size, rc_client_t* client);
    static void serverCall(const rc_api_request_t* request, rc_client_server_callback_t callback,
                           void* data, rc_client_t* client);
    static void onEvent(const rc_client_event_t* event, rc_client_t* client);
    static void onLogin(int result, const char* error, rc_client_t* client, void* self);
    static void onGame(int result, const char* error, rc_client_t* client, void* self);
    void push(const std::vector<std::string>& fields);

    EmulationSession& session_;
    rc_client_t* client_;
    std::string gamePath_;
    rc_libretro_memory_regions_t memory_{};
    bool memoryReady_ = false;

    std::mutex mutex_;
    std::condition_variable changed_;
    uint32_t nextId_ = 1;
    std::deque<Request> requests_;
    std::unordered_map<uint32_t, Pending> pending_;
    std::deque<std::string> events_;
};

}  // namespace romm
