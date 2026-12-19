#include "achievements.h"

namespace romm {

namespace {
constexpr char kField = '\x1f';

// rc_libretro's lookup callback carries no context; one session per process.
EmulationSession* g_memorySession = nullptr;

void coreMemory(uint32_t id, rc_libretro_core_memory_info_t* info) {
    info->data = static_cast<uint8_t*>(g_memorySession->rawMemoryData(id));
    info->size = g_memorySession->rawMemorySize(id);
}

std::string clean(const char* text) {
    std::string result(text == nullptr ? "" : text);
    for (char& c : result) {
        if (c == kField || c == '\n' || c == '\r') c = ' ';
    }
    return result;
}
}  // namespace

Achievements::Achievements(EmulationSession& session)
    : session_(session), client_(rc_client_create(readMemory, serverCall)) {
    rc_client_set_userdata(client_, this);
    rc_client_set_event_handler(client_, onEvent);
    rc_client_set_hardcore_enabled(client_, 0);
    // Memory is only stable between two frames, i.e. inside frame().
    rc_client_set_allow_background_memory_reads(client_, 0);
}

Achievements::~Achievements() {
    rc_client_destroy(client_);
    if (memoryReady_) rc_libretro_memory_destroy(&memory_);
}

void Achievements::start(const std::string& user, const std::string& token,
                         const std::string& gamePath) {
    gamePath_ = gamePath;
    rc_client_begin_login_with_token(client_, user.c_str(), token.c_str(), onLogin, this);
}

void Achievements::frame() { rc_client_do_frame(client_); }
void Achievements::idle() { rc_client_idle(client_); }
void Achievements::stateLoaded() { rc_client_reset(client_); }

void Achievements::onLogin(int result, const char* /*error*/, rc_client_t* client, void* data) {
    auto* self = static_cast<Achievements*>(data);
    if (result != RC_OK) {
        // Only a refused login asks the player to act; no network is normal.
        const bool refused = result == RC_INVALID_CREDENTIALS || result == RC_EXPIRED_TOKEN ||
                             result == RC_ACCESS_DENIED;
        self->push({refused ? "login" : "offline"});
        return;
    }
    rc_client_begin_identify_and_load_game(client, RC_CONSOLE_UNKNOWN, self->gamePath_.c_str(),
                                           nullptr, 0, onGame, self);
}

void Achievements::onGame(int result, const char* /*error*/, rc_client_t* client, void* data) {
    auto* self = static_cast<Achievements*>(data);
    if (result != RC_OK || rc_client_get_game_info(client) == nullptr) {
        self->push({result == RC_NO_GAME_LOADED ? "none" : "offline"});
        return;
    }
    rc_client_user_game_summary_t summary{};
    rc_client_get_user_game_summary(client, &summary);
    if (summary.num_core_achievements == 0) {
        self->push({"none"});
        return;
    }
    self->push({"loaded", clean(rc_client_get_game_info(client)->title),
                std::to_string(summary.num_unlocked_achievements),
                std::to_string(summary.num_core_achievements)});
}

uint32_t Achievements::readMemory(uint32_t address, uint8_t* buffer, uint32_t size,
                                  rc_client_t* client) {
    auto* self = static_cast<Achievements*>(rc_client_get_userdata(client));
    if (!self->memoryReady_) {
        const rc_client_game_t* game = rc_client_get_game_info(client);
        if (game == nullptr) return 0;
        g_memorySession = &self->session_;
        const auto& descriptors = self->session_.memoryDescriptors();
        retro_memory_map map{descriptors.data(), static_cast<unsigned>(descriptors.size())};
        rc_libretro_memory_init(&self->memory_, descriptors.empty() ? nullptr : &map, coreMemory,
                                game->console_id);
        self->memoryReady_ = true;
    }
    return rc_libretro_memory_read(&self->memory_, address, buffer, size);
}

void Achievements::serverCall(const rc_api_request_t* request, rc_client_server_callback_t callback,
                              void* data, rc_client_t* client) {
    auto* self = static_cast<Achievements*>(rc_client_get_userdata(client));
    std::lock_guard<std::mutex> lock(self->mutex_);
    const uint32_t id = self->nextId_++;
    self->pending_[id] = {callback, data};
    self->requests_.push_back({id, request->url ? request->url : "",
                               request->post_data ? request->post_data : "",
                               request->content_type ? request->content_type : ""});
    self->changed_.notify_all();
}

bool Achievements::takeRequest(std::chrono::milliseconds timeout, Request& out) {
    std::unique_lock<std::mutex> lock(mutex_);
    changed_.wait_for(lock, timeout, [this] { return !requests_.empty(); });
    if (requests_.empty()) return false;
    out = requests_.front();
    requests_.pop_front();
    return true;
}

void Achievements::respond(uint32_t id, int status, const std::string& body) {
    Pending pending{};
    {
        std::lock_guard<std::mutex> lock(mutex_);
        const auto found = pending_.find(id);
        if (found == pending_.end()) return;
        pending = found->second;
        pending_.erase(found);
    }
    rc_api_server_response_t response{};
    response.body = body.c_str();
    response.body_length = body.size();
    response.http_status_code =
        status > 0 ? status : RC_API_SERVER_RESPONSE_RETRYABLE_CLIENT_ERROR;
    pending.callback(&response, pending.data);
}

void Achievements::onEvent(const rc_client_event_t* event, rc_client_t* client) {
    auto* self = static_cast<Achievements*>(rc_client_get_userdata(client));
    if (event->type == RC_CLIENT_EVENT_ACHIEVEMENT_TRIGGERED) {
        char url[256] = "";
        rc_client_achievement_get_image_url(event->achievement, RC_CLIENT_ACHIEVEMENT_STATE_UNLOCKED,
                                            url, sizeof(url));
        self->push({"unlocked", clean(event->achievement->title),
                    clean(event->achievement->description),
                    std::to_string(event->achievement->points), url});
    } else if (event->type == RC_CLIENT_EVENT_GAME_COMPLETED) {
        const rc_client_game_t* game = rc_client_get_game_info(client);
        self->push({"completed", clean(game ? game->title : "")});
    }
}

void Achievements::push(const std::vector<std::string>& fields) {
    std::string line;
    for (const auto& field : fields) {
        if (!line.empty()) line.push_back(kField);
        line += field;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    events_.push_back(line);
}

std::string Achievements::takeEvent() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (events_.empty()) return "";
    std::string event = events_.front();
    events_.pop_front();
    return event;
}

std::string Achievements::list() {
    std::string out;
    auto* list = rc_client_create_achievement_list(client_, RC_CLIENT_ACHIEVEMENT_CATEGORY_CORE,
                                                   RC_CLIENT_ACHIEVEMENT_LIST_GROUPING_LOCK_STATE);
    if (list == nullptr) return out;
    for (uint32_t b = 0; b < list->num_buckets; ++b) {
        for (uint32_t i = 0; i < list->buckets[b].num_achievements; ++i) {
            const rc_client_achievement_t* a = list->buckets[b].achievements[i];
            const bool unlocked = a->unlocked != RC_CLIENT_ACHIEVEMENT_UNLOCKED_NONE;
            char url[256] = "";
            rc_client_achievement_get_image_url(
                a, unlocked ? RC_CLIENT_ACHIEVEMENT_STATE_UNLOCKED : RC_CLIENT_ACHIEVEMENT_STATE_ACTIVE,
                url, sizeof(url));
            out += unlocked ? "1" : "0";
            for (const std::string& field :
                 {clean(a->title), clean(a->description), std::to_string(a->points),
                  clean(a->measured_progress), std::string(url)}) {
                out.push_back(kField);
                out += field;
            }
            out.push_back('\n');
        }
    }
    rc_client_destroy_achievement_list(list);
    return out;
}

std::string Achievements::userAgentClause() {
    char buffer[64] = "";
    rc_client_get_user_agent_clause(client_, buffer, sizeof(buffer));
    return buffer;
}

}  // namespace romm
