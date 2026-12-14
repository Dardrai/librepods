// SPDX-License-Identifier: GPL-3.0-or-later
// Private measurement only, installed on the hash-matched Pixel 17 image.
// Observe the control callback pair after AVCT reassembly, before AVRC
// consumes the reply. Never modify, suppress or synthesize control packets.
namespace volume {
ExactVolumeLedger ledger;
std::mutex guard;
void *open_cb = nullptr, *send_cb = nullptr, *receive_cb = nullptr;
std::atomic<bool> ready{false};
using Link = void (*)(uint8_t, unsigned, unsigned, const uint8_t*);
using Send = uint16_t (*)(uint8_t, uint8_t, uint8_t, void*);
using Receive = void (*)(uint8_t, uint8_t, uint8_t, void*);

uint64_t elapsed() {
    timespec t{};
    if (clock_gettime(CLOCK_BOOTTIME, &t)) return 0;
    return uint64_t(t.tv_sec)*1000 + t.tv_nsec/1000000;
}
void connection(uint8_t handle, unsigned event, unsigned status, const uint8_t* address) {
    if (ready.load() && event <= 3) {
        std::lock_guard<std::mutex> lock(guard);
        ledger.link(handle, event, status, address);
    }
    reinterpret_cast<Link>(open_cb)(handle, event, status, address);
}

// BT_HDR transfers to the original callback. Copy only fixed volume PDUs.
struct Control {
    uint8_t avc[15]{};
    size_t size = 0;
    explicit Control(const void* packet) {
        if (!packet) return;
        struct Header { uint16_t event, length, offset, layer; } hdr{};
        std::memcpy(&hdr, packet, sizeof(hdr));
        if (hdr.length < 11 || hdr.length > sizeof(avc) || hdr.offset > 1024) return;
        auto* raw = static_cast<const uint8_t*>(packet) + sizeof(hdr) + hdr.offset;
        if (raw[6] != 0x31 && raw[6] != 0x50) return;
        size = hdr.length;
        std::memcpy(avc, raw, size);
    }
    void observe(uint8_t handle, uint8_t label, bool response) const {
        std::lock_guard<std::mutex> lock(guard);
        ledger.packet(handle, label, response, avc, size, elapsed());
    }
};
uint16_t sent(uint8_t handle, uint8_t label, uint8_t cr, void* packet) {
    const bool command = ready.load() && cr == 0;
    Control value(command ? packet : nullptr);
    const auto status = reinterpret_cast<Send>(send_cb)(handle, label, cr, packet);
    if (command && !status) value.observe(handle, label, false);
    return status;
}
void received(uint8_t handle, uint8_t label, uint8_t cr, void* packet) {
    if (ready.load() && cr == 2) Control(packet).observe(handle, label, true);
    reinterpret_cast<Receive>(receive_cb)(handle, label, cr, packet);
}
} // namespace volume

bool prepare_volume(const Image& image, RuntimeHook install, RuntimeUnhook remove) {
    ResolvedHook hooks[] = {
        {image.function("_ZL15avrc_ctrl_cbackh11tAVCT_EVENT10AvctResultPK10RawAddress"),
            reinterpret_cast<void*>(volume::connection), &volume::open_cb},
        {image.function("_Z18AVCT_ControlMsgReqhhhP6BT_HDR"),
            reinterpret_cast<void*>(volume::sent), &volume::send_cb},
        {image.function("_ZL22avrc_msg_control_cbackhhhP6BT_HDR"),
            reinterpret_cast<void*>(volume::received), &volume::receive_cb},
    };
    if (!hook_transaction(hooks, 3, install, remove)) return false;
    volume::ready.store(true);
    return true;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_me_kavishdevar_librepods_utils_NativeBridge_volumeProof(JNIEnv* env, jobject, jbyteArray address) {
    if (!volume::ready.load() || !address || env->GetArrayLength(address) != 6) return nullptr;
    uint8_t peer[6]{};
    env->GetByteArrayRegion(address, 0, 6, reinterpret_cast<jbyte*>(peer));
    if (env->ExceptionCheck()) return nullptr;
    ExactVolumeProof p{};
    {
        std::lock_guard<std::mutex> lock(volume::guard);
        p = volume::ledger.read(peer);
    }
    const jlong values[] = {jlong(p.generation), jlong(p.serial), jlong(p.confirmedMs),
                            p.level, p.request, p.accepted, p.label, p.pending};
    auto result = env->NewLongArray(8);
    if (result) env->SetLongArrayRegion(result, 0, 8, values);
    return result;
}
