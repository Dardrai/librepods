// SPDX-License-Identifier: GPL-3.0-or-later
#include "pixel17_runtime.h"
#include "pixel17_codec.h"
#include "pixel17_contract.h"
#include "pixel17_registry.h"
#include "pixel17_wire_hooks.h"
#include "pixel17_cohort.h"
#include "pixel17_vtable_contract.h"
#include "pixel17_wire_contract.h"
#include "pixel17_hci.h"
#include "pixel17_game_host.h"
#include "pixel17_game_runtime.h"
#include "pixel17_packet_policy.h"
#include "pixel17_pcm_queue.h"
#include "encoder_interface.h"
#include "hook_transaction.h"
#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
#include "pixel17_rtp_trial.h"
#include "pixel17_rtp_packet.h"
#include "rtp_overwait_ledger.h"
#endif
#include <algorithm>
#include <atomic>
#include <cstring>
#include <new>
#include <mutex>
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
#include "owned_fdk_encoder.h"
#if LIBREPODS_HEARING_BENCH
#include "exact_volume.h"
#include <jni.h>
#endif
#include "pixel17_pcm_recovery_counters.h"
#include <android/log.h>
#include <cerrno>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <memory>
#include <time.h>
#include <sys/system_properties.h>
#include <pthread.h>
#if LIBREPODS_SHORT_MOTION_TRIAL
#include "../fluoride_hooks.h"
#endif
#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
#include <stdlib.h>
#endif
extern "C" {
#include "xz_private.h"
}
#endif

namespace eld {
namespace {
std::atomic<bool> prepared{false}, enabled{false}, poisoned{false}, published{false};
std::atomic<bool> initial_slot_free{false};
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
constexpr bool kPixel17CatchUpExperiment = true;
PixelPcmRecoveryCounters pcm_recovery_counters;
void log(const char* text) { __android_log_print(ANDROID_LOG_INFO,"LibrePodsELD","Pixel17: %s",text); }
#if LIBREPODS_PACKET_PAIR_TRIAL
bool pair_frames(uint64_t generation) {
    char mode[PROP_VALUE_MAX]{};
    if (__system_property_get("log.tag.LibrePodsTwoAu", mode) != 2 || std::strcmp(mode, "on")) return false;
    const auto game = pixel17_game_status();
    return game.holding && !game.cancelled && game.owner.encoder_generation == generation;
}
#endif
struct Loaded {
    uintptr_t base=0;
    const Elf64_Phdr* phdr=nullptr;
    size_t count=0;
    const char* path=nullptr;
    unsigned matches=0;
};
const char* basename(const char* p) { const auto* slash=p?std::strrchr(p,'/'):nullptr; return slash?slash+1:(p?p:""); }
int find(dl_phdr_info* info,size_t,void* opaque) {
    if(std::strcmp(basename(info->dlpi_name),"libbluetooth_jni.so")) return 0;
    auto& found=*static_cast<Loaded*>(opaque);
    if(++found.matches==1) { found.base=info->dlpi_addr; found.phdr=info->dlpi_phdr;
        found.count=info->dlpi_phnum; found.path=info->dlpi_name; }
    return 0;
}
bool permissions(uintptr_t address,size_t bytes,unsigned flags,bool exact=false) {
    // Android heap pointers retain a TBI tag; /proc maps contain virtual addresses.
    // Normalize this numeric lookup only. Every access and deallocation keeps its original tag.
    address&=UINT64_C(0x00ffffffffffffff);
    if(!address || !bytes || bytes>UINTPTR_MAX-address) return false;
    FILE* file=fopen("/proc/self/maps","r"); if(!file) return false;
    char line[1024],mode[5]; unsigned long long begin,end; bool ok=false;
    while(fgets(line,sizeof(line),file)) if(sscanf(line,"%llx-%llx %4s",&begin,&end,mode)==3 &&
        address>=begin && address+bytes<=end) {
        ok=mode[0]=='r' && (!(flags&2) || mode[1]=='w') && (!(flags&1) || mode[2]=='x') &&
            (!exact || ((mode[1]=='w')==bool(flags&2) && (mode[2]=='x')==bool(flags&1)));
        break;
    }
    fclose(file); return ok;
}
bool readable(const void* p,size_t bytes) {
    const auto address=reinterpret_cast<uintptr_t>(p);
    const bool valid=permissions(address,bytes,4);
#if defined(LIBREPODS_NATIVE_TRACE) && LIBREPODS_NATIVE_TRACE
    static std::atomic<bool> reported_tag{false};
    if((address>>56) && !reported_tag.exchange(true)) __android_log_print(ANDROID_LOG_INFO,"LibrePodsELD",
        "Pixel17: tagged host range tag=%u bytes=%zu mapped=%d (pointer retained)",
        static_cast<unsigned>(address>>56),bytes,valid);
#endif
    return valid;
}
struct Image {
    Loaded loaded{};
    const uint8_t* data=nullptr;
    size_t size=0;
    SymbolImage symbols;
    ~Image() { if(data) munmap(const_cast<uint8_t*>(data),size); }
    bool open(void* module) {
        dl_iterate_phdr(find,&loaded);
        if(loaded.matches!=1 || !loaded.base || !loaded.path || loaded.path[0]!='/' ||
           !loaded.phdr || !loaded.count || loaded.count>128) return false;
        int fd=::open(loaded.path,O_RDONLY|O_CLOEXEC); if(fd<0) return false;
        struct stat status{};
        if(fstat(fd,&status) || !S_ISREG(status.st_mode) || status.st_size<64 || status.st_size>128*1024*1024) {
            close(fd); return false;
        }
        size=static_cast<size_t>(status.st_size);
        void* mapping=mmap(nullptr,size,PROT_READ,MAP_PRIVATE,fd,0); close(fd);
        if(mapping==MAP_FAILED) return false;
        data=static_cast<const uint8_t*>(mapping);
        if(!symbols.open(data,size)) return false;
        const auto* header=reinterpret_cast<const Elf64_Ehdr*>(data);
        if(header->e_phnum!=loaded.count || header->e_phoff>size ||
           loaded.count*sizeof(Elf64_Phdr)>size-header->e_phoff ||
           std::memcmp(data+header->e_phoff,loaded.phdr,loaded.count*sizeof(Elf64_Phdr))) return false;
        const void* anchor=dlsym(module,"JNI_OnLoad"); Dl_info origin{}; ImageSymbol symbol;
        return anchor && dladdr(anchor,&origin) && reinterpret_cast<uintptr_t>(origin.dli_fbase)==loaded.base &&
            symbols.resolve("JNI_OnLoad",true,&symbol) && reinterpret_cast<uintptr_t>(anchor)-loaded.base==symbol.address;
    }
    void* function(const char* name,ImageSymbol* found=nullptr) const {
        ImageSymbol symbol;
        if(!pixel17_resolve_context(symbols,name,&symbol)) return nullptr;
        auto* target=function(symbol);
        if(target && found) *found=symbol;
        return target;
    }
    void* function(const ImageSymbol& symbol) const {
        if(symbol.size<4 || symbol.size>65536 ||
           symbol.address>UINTPTR_MAX-loaded.base || symbol.size>UINTPTR_MAX-loaded.base-symbol.address) return nullptr;
        const auto* bytes=symbols.bytes(symbol.address,symbol.size,5);
        auto* target=reinterpret_cast<void*>(loaded.base+symbol.address);
        if(!bytes || !permissions(reinterpret_cast<uintptr_t>(target),symbol.size,5,true) ||
           std::memcmp(target,bytes,symbol.size)) return nullptr;
        return target;
    }
    void* writable(uint64_t address,size_t bytes) const {
        if(!address || !bytes || address>UINTPTR_MAX-loaded.base ||
           bytes>UINTPTR_MAX-loaded.base-address) return nullptr;
        bool mapped=false;
        for(size_t i=0;i<loaded.count;++i) {
            const auto& p=loaded.phdr[i];
            if(p.p_type==PT_LOAD && (p.p_flags&(PF_R|PF_W|PF_X))==(PF_R|PF_W) &&
               address>=p.p_vaddr && address-p.p_vaddr<=p.p_memsz && bytes<=p.p_memsz-(address-p.p_vaddr))
                mapped=true;
        }
        auto* target=reinterpret_cast<void*>(loaded.base+address);
        return mapped && permissions(reinterpret_cast<uintptr_t>(target),bytes,6,true) ? target : nullptr;
    }
    bool vtable(const uintptr_t* table) const {
        auto va=reinterpret_cast<uintptr_t>(table);
        if(va<loaded.base+2*sizeof(uintptr_t) || !permissions(va-16,11*sizeof(uintptr_t),4,true) ||
           !symbols.bytes(va-loaded.base-16,11*sizeof(uintptr_t),4)) return false;
        for(size_t i=0;i<9;++i) {
            if(table[i]<loaded.base) return false;
            ImageSymbol symbol;
            if(!symbols.resolve_address(table[i]-loaded.base,true,&symbol) || symbol.size>65536 ||
               !permissions(table[i],symbol.size,5,true)) return false;
            const auto* bytes=symbols.bytes(symbol.address,symbol.size,5);
            if(!bytes || std::memcmp(reinterpret_cast<const void*>(table[i]),bytes,symbol.size)) return false;
        }
        return true;
    }
};
using Allocate=void* (*)(size_t,const std::nothrow_t&);
Allocate native_allocate=nullptr;
void (*native_release)(void*,size_t)=nullptr;
void* (*packet_allocate)(size_t)=nullptr;
void (*packet_release)(void*)=nullptr;
void (*construct)(void*,int32_t)=nullptr;
bool (*provider)(int32_t)=nullptr;
void* (*hardware_manager)()=nullptr;
bool (*hardware_supports)(const void*,int32_t)=nullptr;
bool current_provider(int32_t index) {
    const auto* manager=hardware_manager();
    return !manager || hardware_supports(manager,index);
}
struct Peer { uint8_t bytes[6]; };
Peer (*active_peer)(void*)=nullptr;
void (*on_registered)()=nullptr;
std::unique_ptr<Pixel17Cohort> cohort;
Pixel17RegistryBindings registries{};
void* allocate(size_t size) { return native_allocate(size,std::nothrow); }
void release(void* p,size_t size) { native_release(p,size); }
bool admissible() {
    return prepared.load(std::memory_order_acquire) && enabled.load() && initial_slot_free.load() && !poisoned.load() &&
        encoder_ready() && pixel17_wire_ready() && provider && !provider(5);
}
bool wire_active() { return prepared.load(std::memory_order_acquire); }
bool quarantined() { return poisoned.load() || !enabled.load(); }
bool verified_mustang_image(const Image& image) {
    static constexpr uint8_t expected[32] = {
        0x5d,0x96,0xa1,0xd6,0xd9,0x13,0x26,0x5d,0x5b,0x91,0x83,0x39,0xac,0xa2,0xf2,0x13,
        0xe0,0xde,0xbe,0x27,0xff,0x52,0x6d,0xab,0x79,0x90,0xed,0x18,0x48,0x7b,0xe7,0x54};
    xz_sha256 hash;
    xz_sha256_reset(&hash);
    xz_sha256_update(image.data,image.size,&hash);
    return xz_sha256_validate(expected,&hash);
}
#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
std::atomic<bool> rtp_installed{false};
std::atomic<uint64_t> rtp_stamped{0};
uint64_t rtp_cookie = 0;
void* original_write = nullptr;
void* (*rtp_avdt_scb)(uint8_t) = nullptr;
uint64_t boottime_ns() noexcept;
struct RtpStats {
    uint64_t eligible = 0, rejected = 0, retries = 0, adjusted = 0, skips = 0;
    pixel17_rtp::WriteCounters l2cap;
    pixel17_rtp::WriteTiming timing;
    uint64_t timing_media_generation = 0, timing_started_ns = 0;
    uint32_t timing_encoder = 0;
    uint64_t media = 0;
    uintptr_t stream = 0;
    uint16_t cid = 0, stock = 0, sent = 0, au = 0, offset = 0;
    uint32_t timestamp = 0;
    uint16_t skip = 0, skip_stock = 0, skip_sent = 0, skip_au = 0;
    uint32_t skip_ts = 0;
    uint64_t skip_gap_us = 0;
    uint16_t prev_stock = 0, prev_sent = 0, prev_au = 0;
    uint32_t prev_ts = 0;
};
RtpStats rtp_stats;
RtpOverwaitLedger rtp_ledger;
std::mutex rtp_mutex;
struct RtpWarmBoundary {
    uint64_t media_generation = 0, started_ns = 0, ready_us = 0;
    uint32_t encoder_generation = 0;
};
RtpWarmBoundary rtp_boundary;
uint64_t rtp_revision = 0;

struct RtpWrite {
    RtpOverwaitLedger ledger;
    RtpWarmBoundary boundary;
    uint64_t revision, channel, gap_us;
    uintptr_t identity;
    uint32_t timestamp;
    uint16_t cid, stock, sent, au, skip;
    bool active, measure_timing;
};
enum class RtpWriteScope { OtherRoute, SelectedRoute, NewPacket };

RtpWriteScope prepare_rtp_write(void* stream, PacketHeader* packet, RtpWrite& write) {
    // The pinned AVDT media caller owns the packet through this call. Validate the
    // selected channel and original, single-AU allocation before touching its RTP.
    if (!pixel17_game_host_is_event_thread()) return RtpWriteScope::OtherRoute;
    auto route = pixel17_game_host_snapshot();
    if (!route.transport_generation || !route.avdt_handle || !route.media_cid ||
        rtp_avdt_scb(route.avdt_handle) != stream) return RtpWriteScope::OtherRoute;
    const auto identity = reinterpret_cast<uintptr_t>(stream);
    const auto channel = route.transport_generation;
    const auto sent_cookie = rtp_cookie ^ identity ^ channel;
    pixel17_rtp::Media m{};
    const bool owned = pixel17_rtp::read_media(packet, rtp_cookie, sent_cookie, &m);
    const bool active = owned && m.tag.phase != pixel17_rtp::Phase::Sent &&
        pixel17_game_host_rtp_owner(route, m.tag.generation) && !quarantined();
    const bool steady = active && m.tag.phase == pixel17_rtp::Phase::QueuedWarm &&
        route.started_ns && route.media_generation;
    const bool warm = steady && (!m.tag.value || encoder_rtp_can_adjust(m.tag.generation));
    std::lock_guard<std::mutex> lock(rtp_mutex);
    const bool same = channel == rtp_stats.media && identity == rtp_stats.stream;
    // Keep an established serial translation through feeding reset, Stop and A/B
    // changes. Only a current, independently validated owner may add a new skip.
    if (!owned || route.transport_generation != channel || (!active && !same)) {
        ++rtp_stats.rejected;
        rtp_boundary = {};
        rtp_stats.timing.break_run();
        ++rtp_revision;
        return RtpWriteScope::SelectedRoute;
    }
    if (m.tag.phase == pixel17_rtp::Phase::Sent) {
        if (same) {
            m.rtp[2] = static_cast<uint8_t>(m.tag.value >> 8);
            m.rtp[3] = static_cast<uint8_t>(m.tag.value);
            ++rtp_stats.retries;
        }
        return RtpWriteScope::SelectedRoute;
    }
    const auto now_us = warm ? boottime_ns() / 1000 : 0;
    const bool continuous = same && rtp_boundary.media_generation == route.media_generation &&
        rtp_boundary.started_ns == route.started_ns && rtp_boundary.encoder_generation == m.tag.generation;
    // Both the producer and the selected media channel must have gone quiet.
    // In particular, draining AVDT's queue is not an encoder supply stall.
    const uint16_t candidate = continuous && rtp_overwait_skip(rtp_boundary.ready_us, now_us) ? m.tag.value : 0;
    const uint16_t prior = same ? rtp_ledger.offset() : 0;
    auto ledger = rtp_ledger;
    const uint16_t sent = ledger.adjust(channel, identity, m.stock, m.timestamp, m.au, candidate);
    m.rtp[2] = static_cast<uint8_t>(sent >> 8);
    m.rtp[3] = static_cast<uint8_t>(sent);
    pixel17_rtp::write_tag(packet, {m.tag.generation, sent, pixel17_rtp::Phase::Sent}, sent_cookie);
    write = {ledger, {route.media_generation, route.started_ns, now_us, m.tag.generation},
        ++rtp_revision, channel, candidate ? now_us - rtp_boundary.ready_us : 0,
        identity, m.timestamp, route.media_cid, m.stock, sent, m.au,
        static_cast<uint16_t>(ledger.offset() - prior), active, steady};
    rtp_boundary = {};
    return RtpWriteScope::NewPacket;
}

void complete_rtp_write(const RtpWrite& write, RtpWriteScope scope, uint8_t result,
                        uint64_t entry_us, uint64_t submit_us, uint64_t ended_us) {
    // The pinned L2CAP writer consumes the allocation on every return path.
    std::lock_guard<std::mutex> lock(rtp_mutex);
    const auto outcome = rtp_stats.l2cap.observe(result);
    if (scope != RtpWriteScope::NewPacket || write.revision != rtp_revision) return;
    if (outcome == pixel17_rtp::WriteResult::Refused) {
        rtp_stats.timing.break_run();
        return;
    }
    const auto& boundary = write.boundary;
    auto& timing = rtp_stats.timing;
    if (rtp_stats.media != write.channel || rtp_stats.stream != write.identity ||
        rtp_stats.timing_media_generation != boundary.media_generation ||
        rtp_stats.timing_started_ns != boundary.started_ns ||
        rtp_stats.timing_encoder != boundary.encoder_generation) {
        timing = {};
        rtp_stats.timing_media_generation = boundary.media_generation;
        rtp_stats.timing_started_ns = boundary.started_ns;
        rtp_stats.timing_encoder = boundary.encoder_generation;
    }
    timing.observe(entry_us, submit_us, ended_us, write.sent, write.timestamp);
    rtp_ledger = write.ledger;
    if (outcome == pixel17_rtp::WriteResult::Accepted) rtp_boundary = write.boundary;
    rtp_stats.eligible += write.active;
    rtp_stats.adjusted += write.sent != write.stock;
    rtp_stats.offset = write.ledger.offset();
    if (write.skip) {
        rtp_stats.prev_stock = rtp_stats.stock;
        rtp_stats.prev_sent = rtp_stats.sent;
        rtp_stats.prev_au = rtp_stats.au;
        rtp_stats.prev_ts = rtp_stats.timestamp;
        ++rtp_stats.skips;
        rtp_stats.skip = write.skip;
        rtp_stats.skip_stock = write.stock;
        rtp_stats.skip_sent = write.sent;
        rtp_stats.skip_au = write.au;
        rtp_stats.skip_ts = write.timestamp;
        rtp_stats.skip_gap_us = write.gap_us;
    }
    rtp_stats.media = write.channel;
    rtp_stats.stream = write.identity;
    rtp_stats.cid = write.cid;
    rtp_stats.stock = write.stock;
    rtp_stats.sent = write.sent;
    rtp_stats.au = write.au;
    rtp_stats.timestamp = write.timestamp;
}
uint8_t rtp_write(uint8_t channel, void* ccb, void* stream, PacketHeader* packet) {
    const auto forward = reinterpret_cast<decltype(&rtp_write)>(original_write);
    if (!forward) return 0; // L2CAP_DW_FAILED. A valid detour always has its trampoline.
    RtpWrite write{};
    const bool probe = channel == 1 && ccb && stream && packet && rtp_installed.load(std::memory_order_acquire);
    const auto entry_us = probe ? boottime_ns() / 1000 : 0;
    const auto scope = probe ? prepare_rtp_write(stream, packet, write) : RtpWriteScope::OtherRoute;
    const auto submit_us = write.measure_timing ? boottime_ns() / 1000 : 0;
    const auto result = forward(channel, ccb, stream, packet);
    if (scope != RtpWriteScope::OtherRoute) {
        const auto ended_us = submit_us ? boottime_ns() / 1000 : 0;
        complete_rtp_write(write, scope, result, entry_us, submit_us, ended_us);
    }
    return result;
}
bool prepare_rtp(const Image& image, RuntimeHook install, RuntimeUnhook remove) {
    // Only the SDK 37 artifact whose RTP/SCMS/fragment/write path was inspected.
    if (!verified_mustang_image(image)) return false;
    const char* callers[] = {"_Z32bta_av_co_audio_source_data_pathPKhPj", "_Z16bta_av_data_pathP11tBTA_AV_SCBP12tBTA_AV_DATA",
        "_Z22avdt_scb_hdl_write_reqP8AvdtpScbP13tAVDT_SCB_EVT", "_Z20avdt_scb_chk_snd_pktP8AvdtpScbP13tAVDT_SCB_EVT"};
    for (const auto* caller : callers) if (!image.function(caller)) return false;
    rtp_avdt_scb = reinterpret_cast<decltype(rtp_avdt_scb)>(image.function(kPixel17GameAvdtScb));
    auto* target = image.function("_Z17avdt_ad_write_reqhP8AvdtpCcbP8AvdtpScbP6BT_HDR");
    if (!rtp_avdt_scb || !target) return false;
    arc4random_buf(&rtp_cookie, sizeof(rtp_cookie));
    const ResolvedHook hook{target, reinterpret_cast<void*>(rtp_write), &original_write};
    if (!hook_transaction(&hook, 1, install, remove)) return false;
    rtp_installed.store(true, std::memory_order_release);
    return true;
}
void dump_rtp(int fd) {
    RtpStats s;
    { std::lock_guard<std::mutex> lock(rtp_mutex); s = rtp_stats; }
    dprintf(fd, "  RTP boundary: ready=%d stamped=%llu eligible=%llu rejected=%llu retries=%llu adjusted=%llu skips=%llu media=%llu cid=%u stock=%u sent=%u au=%u ts=%u offset=%u last_skip=%u skip_stock=%u skip_sent=%u skip_au=%u skip_ts=%u prev_stock=%u prev_sent=%u prev_au=%u prev_ts=%u l2cap_congested=%llu l2cap_refused=%llu skip_gap_us=%llu\n",
        pixel17_rtp_ready(), (unsigned long long)rtp_stamped.load(), (unsigned long long)s.eligible,
        (unsigned long long)s.rejected, (unsigned long long)s.retries, (unsigned long long)s.adjusted,
        (unsigned long long)s.skips, (unsigned long long)s.media, s.cid, s.stock, s.sent, s.au,
        s.timestamp, s.offset, s.skip, s.skip_stock, s.skip_sent, s.skip_au, s.skip_ts,
        s.prev_stock, s.prev_sent, s.prev_au, s.prev_ts, (unsigned long long)s.l2cap.congested,
        (unsigned long long)s.l2cap.refused, (unsigned long long)s.skip_gap_us);
    const auto& t = s.timing;
    dprintf(fd, "  RTP send timing: encoder=%u media_generation=%llu samples=%llu last_send_us=%llu max_gap_us=%llu gaps_ge_15ms=%llu last_gap_us=%llu last_gap_end_us=%llu last_gap_seq=%u last_gap_ts=%u max_call_us=%llu calls_ge_5ms=%llu last_slow_end_us=%llu"
                " max_prepare_us=%llu last_gap_prepare_us=%llu max_gap_end_us=%llu max_gap_seq=%u max_gap_ts=%u max_gap_prepare_us=%llu\n",
        s.timing_encoder, (unsigned long long)s.timing_media_generation, (unsigned long long)t.samples,
        (unsigned long long)t.last_send_us, (unsigned long long)t.max_gap_us, (unsigned long long)t.gaps,
        (unsigned long long)t.last_gap_us, (unsigned long long)t.last_gap_end_us, t.last_gap_seq,
        t.last_gap_timestamp, (unsigned long long)t.max_call_us, (unsigned long long)t.slow_calls,
        (unsigned long long)t.last_slow_end_us, (unsigned long long)t.max_prepare_us,
        (unsigned long long)t.last_gap_prepare_us, (unsigned long long)t.max_gap_end_us,
        t.max_gap_seq, t.max_gap_timestamp, (unsigned long long)t.max_gap_prepare_us);
}
#endif
const EncoderInterface* selected_encoder() {
    // Provider policy is checked on selection, never on the 100 Hz packet/header path.
    if(quarantined() || !provider || provider(5)) {
        pixel17_runtime_quarantine("encoder selection or provider admission"); return nullptr;
    }
    return encoder_interface();
}
bool actual_peer(uint8_t* out,size_t size) {
    if(!out || size!=6 || !active_peer) return false;
    const Peer peer=active_peer(nullptr); // Complete leaf contract proves the receiver is unused.
    uint8_t any=0; for(auto v:peer.bytes) any|=v;
    if(!any) return false;
    std::memcpy(out,peer.bytes,6); return true;
}
uint64_t boottime_ns() noexcept {
    timespec now{};
    if(clock_gettime(CLOCK_BOOTTIME,&now) || now.tv_sec<0 || now.tv_nsec<0 || now.tv_nsec>=1000000000 ||
       uint64_t(now.tv_sec)>(UINT64_MAX-uint64_t(now.tv_nsec))/1000000000) return 0;
    return uint64_t(now.tv_sec)*1000000000+uint64_t(now.tv_nsec);
}
uint64_t boottime_us() { return boottime_ns()/1000; }
std::atomic<bool> media_timing_installed{false};
std::mutex media_timing_mutex;
Pixel17MediaTiming media_timing;
void* original_send_acl = nullptr;
// Pinned HciHalImpl::sendAclData takes a nontrivial, caller-owned vector by address on AArch64.
void send_acl_observing_timing(void* hal, void* vector) {
    const auto forward = reinterpret_cast<decltype(&send_acl_observing_timing)>(original_send_acl);
    if (!forward) return;
    if (vector && media_timing_installed.load(std::memory_order_acquire)) {
        uintptr_t bounds[2];
        std::memcpy(bounds, vector, sizeof(bounds));
        const auto packet = bounds[0] && bounds[1] >= bounds[0]
            ? Pixel17MediaPacket::parse(reinterpret_cast<const uint8_t*>(bounds[0]), bounds[1]-bounds[0])
            : Pixel17MediaPacket{};
        if (packet.cid) {
            const auto route = pixel17_game_host_snapshot();
            std::lock_guard<std::mutex> lock(media_timing_mutex);
            media_timing.observe(route, packet, boottime_us());
        }
    }
    forward(hal, vector);
}
bool prepare_media_timing(const Image& image, RuntimeHook install, RuntimeUnhook remove) {
    ImageSymbol symbol;
    if (!image.symbols.resolve("_ZN9bluetooth3hal10HciHalImpl11sendAclDataENSt3__16vectorIhNS2_9allocatorIhEEEE",
            true, &symbol) || symbol.address != 0xd4e604 || symbol.size != 0xc4) return false;
    auto* entry = image.function(symbol);
    if (!entry) return false;
    const ResolvedHook hook{entry, reinterpret_cast<void*>(&send_acl_observing_timing), &original_send_acl};
    if (!hook_transaction(&hook, 1, install, remove)) return false;
    media_timing_installed.store(true, std::memory_order_release);
    return true;
}
void wait_until_boottime_us(uint64_t deadline_us) {
    const timespec deadline{static_cast<time_t>(deadline_us / 1000000),
                            static_cast<long>(deadline_us % 1000000) * 1000};
    while (clock_nanosleep(CLOCK_BOOTTIME, TIMER_ABSTIME, &deadline, nullptr) == EINTR) {}
}
uint64_t game_now(void*) { return boottime_us(); }
bool game_copy(const void* source,size_t bytes,void* out) noexcept {
    if(!out || !readable(source,bytes)) return false;
    std::memcpy(out,source,bytes); return true;
}
bool game_peer(uint8_t* out,size_t size) noexcept { return actual_peer(out,size); }
bool game_encoder(Pixel17GameEncoder* out) noexcept {
    if(!out) return false;
    const auto status=encoder_health();
    out->generation=status.generation; out->active=status.active; out->failed=status.failed;
    out->resetting=status.resetting;
    std::memcpy(out->peer,status.peer,6); return true;
}
void (*packet_type_command)(const void*,uint16_t,uint16_t)=nullptr;
void game_packet_send(uint16_t handle,uint16_t mask) {
    // The admitted complete leaf does not dereference its InterfaceImpl receiver.
    packet_type_command(nullptr,handle,mask);
}
bool prepare_game(const Image& image,RuntimeHook install,RuntimeUnhook remove,bool verified_profile) {
    Pixel17HciSymbols symbols; Pixel17GameLayout layout;
    Pixel17PacketSymbols packets;
    if(!pixel17_hci_contract(image.symbols,&symbols) || !pixel17_game_host_contract(image.symbols,&layout) ||
       !pixel17_packet_contract(image.symbols,&packets)) return false;
    const ImageSymbol complete_contexts[]={symbols.construct,symbols.post,symbols.destroy_callback,
        symbols.main_wrapper,symbols.transmit,symbols.complete_adapter,symbols.view_byte,
        symbols.view_payload,symbols.view_size,packets.command,packets.event,packets.allocate,packets.enqueue};
    for(const auto& context:complete_contexts) if(!image.function(context)) return false;
    size_t context_count=0;
    const auto* contexts=pixel17_game_host_context_names(&context_count);
    if(!contexts || !context_count || context_count>32) return false;
    for(size_t i=0;i<context_count;++i) if(!image.function(contexts[i])) return false;
    auto* main_thread=image.writable(symbols.main_thread,32);
    if(!main_thread) return false;
    Pixel17GameBindings host;
    host.copy=game_copy;
    host.copy_batch=pixel17_game_copy_batch;
    host.scb=reinterpret_cast<decltype(host.scb)>(image.function(kPixel17GameScb));
    host.avdt_scb=reinterpret_cast<decltype(host.avdt_scb)>(image.function(kPixel17GameAvdtScb));
    host.media_cid=reinterpret_cast<decltype(host.media_cid)>(image.function(kPixel17GameCid));
    host.cid_acl=reinterpret_cast<decltype(host.cid_acl)>(image.function(kPixel17GameCidAcl));
    host.peer_acl=reinterpret_cast<decltype(host.peer_acl)>(image.function(kPixel17GamePeerAcl));
    host.active_peer=game_peer;
    host.sco_count=reinterpret_cast<decltype(host.sco_count)>(image.function(kPixel17GameScoCount));
    host.peer_sco=reinterpret_cast<decltype(host.peer_sco)>(image.function(kPixel17GamePeerSco));
    host.encoder=game_encoder; host.now_ns=boottime_ns; host.invalidated=pixel17_game_invalidated;
    Pixel17MainBindings main;
    main.main_thread=main_thread; main.now=game_now;
    main.construct=reinterpret_cast<decltype(main.construct)>(image.function(symbols.construct));
    main.post=reinterpret_cast<decltype(main.post)>(image.function(symbols.post));
    main.destroy_callback=reinterpret_cast<decltype(main.destroy_callback)>(image.function(symbols.destroy_callback));
    Pixel17HciBindings hci;
    hci.transmit=reinterpret_cast<decltype(hci.transmit)>(image.function(symbols.transmit));
    hci.allocate=packet_allocate; hci.release=packet_release; hci.now=game_now;
    hci.view_size=reinterpret_cast<decltype(hci.view_size)>(image.function(symbols.view_size));
    hci.view_byte=reinterpret_cast<decltype(hci.view_byte)>(image.function(symbols.view_byte));
    packet_type_command=reinterpret_cast<decltype(packet_type_command)>(image.function(packets.command));
    Pixel17PacketBindings packet_bindings{hci.view_size,hci.view_byte,game_packet_send,
        pixel17_game_packet_changed,packets.event_name};
    if(!pixel17_packet_prepare(packet_bindings) || !pixel17_game_host_prepare(host,layout) ||
       !pixel17_game_runtime_prepare(main,hci,&pixel17_packet_policy(),pixel17_packet_send,verified_profile)) return false;
    size_t count=0; const auto* specs=pixel17_game_host_hook_specs(&count);
    if(!specs || !count || count>7) { pixel17_game_runtime_disable(); pixel17_game_host_disable(); return false; }
    ResolvedHook hooks[9]{};
    for(size_t i=0;i<count;++i) {
        auto* target=image.function(specs[i].symbol);
        if(!target) { pixel17_game_runtime_disable(); pixel17_game_host_disable(); return false; }
        hooks[i]={target,specs[i].replacement,specs[i].original};
    }
    size_t packet_count=0; const auto* packet_specs=pixel17_packet_hook_specs(&packet_count);
    if(!packet_specs || packet_count!=2) { pixel17_game_runtime_disable(); pixel17_game_host_disable(); return false; }
    for(size_t i=0;i<packet_count;++i) {
        auto* target=image.function(packet_specs[i].symbol);
        if(!target) { pixel17_game_runtime_disable(); pixel17_game_host_disable(); return false; }
        hooks[count+i]={target,packet_specs[i].replacement,packet_specs[i].original};
    }
    // Game is an independent, optional hook transaction. A rejected Game boundary
    // never poisons the working ELD codec or changes its audio route.
    if(!hook_transaction(hooks,count+packet_count,install,remove)) {
        pixel17_game_runtime_disable(); pixel17_game_host_disable(); return false;
    }
    // Stock L2CAP hands the three-byte vendor command to BTM. Its callback at
    // btsnd_hcic_vendor_spec_complete builds {opcode,u16 length,payload*}.
    // Our lower HCI transmit path bypasses BTM. Other product/stack pairs keep stock scheduling.
    if(verified_profile &&
       image.function("_Z26btsnd_hcic_vendor_spec_cmdthPhPFvP13tBTM_VSC_CMPLE") &&
       image.function("_Z25btu_hcif_send_cmd_with_cbtPhhN4base12OnceCallbackIFvRKN9bluetooth3hci19CommandCompleteViewEEEE") &&
       image.function("_ZL31btsnd_hcic_vendor_spec_completePFvP13tBTM_VSC_CMPLEtRKN9bluetooth3hci19CommandCompleteViewE")) {
        const auto& spec=pixel17_stock_priority_hook_spec();
        const ResolvedHook hook{image.function(spec.symbol),spec.replacement,spec.original};
        // On this image L2CAP calls *vendor_slot, and BTM's wrapper tailcalls
        // *transmit_slot synchronously. A redirected interface loses that order.
        const auto* vendor_slot=static_cast<void* const*>(image.writable(0xf18700,sizeof(void*)));
        const auto* transmit_slot=static_cast<decltype(hci.transmit) const*>(image.writable(0xf178d0,sizeof(hci.transmit)));
        if(vendor_slot && *vendor_slot==hook.target && transmit_slot && *transmit_slot==hci.transmit &&
           hook_transaction(&hook,1,install,remove) && !pixel17_game_enable_acl_priority())
            remove(hook.target);
    }
    return true;
}
bool peer_mtu(const void* opaque,uint16_t* out) {
    Pixel17PeerParams value{};
    if(!out || !opaque || !readable(opaque,sizeof(value)) || !pixel17_peer_params(opaque,sizeof(value),&value)) return false;
    *out=value.peer_mtu; return true;
}
void encoder_failed(uint64_t) { pixel17_runtime_quarantine("encoder callback"); }
bool admitted(void*) noexcept { return admissible(); }
void lock_registry(void*,void* registry) { registries.lock(registry); }
void unlock_registry(void*,void* registry) { registries.unlock(registry); }
Pixel17RegistryResult commit(void*,void* const* members,size_t count,int32_t index,int32_t priority,
                              Pixel17RegistryReceipt* receipts) noexcept {
    try {
        const auto result=pixel17_registry_register_many(members,count,index,priority,registries,receipts);
#if defined(LIBREPODS_NATIVE_TRACE) && LIBREPODS_NATIVE_TRACE
        __android_log_print(ANDROID_LOG_INFO,"LibrePodsELD","Pixel17: registry transaction result=%u count=%zu",
            static_cast<unsigned>(result),count);
        for(size_t i=0;i<count && i<8;++i) __android_log_print(ANDROID_LOG_INFO,"LibrePodsELD",
            "Pixel17: registry[%zu] result=%u before=%zu/%zu/%zu/%zu after=%zu/%zu/%zu/%zu",i,
            static_cast<unsigned>(receipts[i].result),receipts[i].before.active,receipts[i].before.disabled,
            receipts[i].before.source,receipts[i].before.sink,receipts[i].after.active,receipts[i].after.disabled,
            receipts[i].after.source,receipts[i].after.sink);
#endif
        if(result==Pixel17RegistryResult::Invalid) for(size_t i=0;i<count && i<8;++i) {
            Pixel17RegistryDiagnostic diagnostic{};
            pixel17_registry_diagnose(members[i],registries,&diagnostic);
            __android_log_print(ANDROID_LOG_ERROR,"LibrePodsELD",
                "Pixel17: registry[%zu] issue=%s container=%u counts=%zu/%zu/%zu/%zu visited=%zu/%zu index=%d/%d priority=%d tail_byte=%u",
                i,pixel17_registry_issue_name(diagnostic.issue),static_cast<unsigned>(diagnostic.container),
                diagnostic.counts.active,diagnostic.counts.disabled,diagnostic.counts.source,diagnostic.counts.sink,
                diagnostic.tree_entries,diagnostic.list_entries,diagnostic.map_index,diagnostic.object_index,
                diagnostic.priority,diagnostic.tail_byte);
        }
        return result;
    }
    catch(...) { return Pixel17RegistryResult::AllocationFailed; }
}
void completed(void*,const Pixel17CohortResult& result) noexcept {
    if(result.issue!=Pixel17CohortIssue::None || !result.committed || !admissible()) {
        pixel17_runtime_quarantine("registry completion admission"); return;
    }
    published.store(true,std::memory_order_release);
    log("six native registries committed; codec identity published");
    if(on_registered) on_registered();
}
// These two trampolines keep all host C++ container arguments opaque.
void* original_cache=nullptr;
void* original_init=nullptr;
void forward_cache(void* self,const void* configs,int32_t rate,void* addresses) {
    reinterpret_cast<void (*)(void*,const void*,int32_t,void*)>(original_cache)(self,configs,rate,addresses);
}
bool forward_init(void* self,int32_t rate) { return reinterpret_cast<bool (*)(void*,int32_t)>(original_init)(self,rate); }
void invalidated(void*,Pixel17CohortIssue issue,bool committed) noexcept {
    __android_log_print(ANDROID_LOG_ERROR,"LibrePodsELD","Pixel17: cohort rejected issue=%u committed=%d",
        static_cast<unsigned>(issue),committed);
    pixel17_runtime_quarantine("registry cohort invalidated");
}
void cache_init(void* self,const void* configs,int32_t rate,void* addresses) {
    cohort->cache_init(self,configs,rate,addresses);
}
bool codec_init(void* self,int32_t rate) { return cohort->registry_init(self,rate); }
template<class T> T field(const void* object,size_t offset) {
    T value; std::memcpy(&value,static_cast<const uint8_t*>(object)+offset,sizeof(value)); return value;
}
const uintptr_t* probe(const Image& image,size_t config_size) {
    const size_t source=0x60+5*config_size+3*kPixel17CodecStorage;
    const size_t object_size=(source+8)&~size_t(7);
    void* object=allocate(object_size); if(!object) return nullptr;
    try { construct(object,10001); } catch(...) { release(object,object_size); return nullptr; }
    const auto* table=field<const uintptr_t*>(object,0);
    // Never dispatch a destructor until its entire address point and targets are validated.
    if(!image.vtable(table) || !pixel17_vtable_contract(image.symbols,image.loaded.base,
            reinterpret_cast<uintptr_t>(table),table-2,11)) {
        log("AAC probe vtable ABI rejected; bounded probe retained until process exit"); return nullptr;
    }
    bool valid=field<int32_t>(object,0x30)==1 && field<uint64_t>(object,0x38)==2 &&
        field<uint8_t>(object,0x40)==6 && !std::memcmp(static_cast<uint8_t*>(object)+0x41,"AAC\0",4) &&
        field<int32_t>(object,0x58)==10001 && field<int32_t>(object,0x5c)==10001 &&
        field<uint8_t>(object,source)==1;
    for(size_t i=0;i<5;++i) valid=valid && field<int32_t>(object,0x60+i*config_size)==1;
    reinterpret_cast<void (*)(void*)>(table[1])(object);
    return valid?table:nullptr;
}
void debug_codec(const void* codec,int fd) {
    if(fd<0) return;
    Pixel17NativeConfig config{};
    if(!pixel17_codec_get_config(codec,&config)) return;
#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
    dump_rtp(fd);
    encoder_rtp_trial_dump(fd);
#endif
    const auto status=encoder_status();
    const auto clock=encoder_clock_status(false); // A diagnostics read must not advance/cancel an adjustment.
    dprintf(fd,"\nApple AAC-ELD source: index=%d priority=%d rate_mask=%u bits_mask=%u channels_mask=%u\n"
        "  Shared encoder: generation=%llu active=%d failed=%d bitrate=%u packets=%llu underflows=%llu host_discards=%llu\n"
        "  Runtime: prepared=%d enabled=%d poisoned=%d published=%d initial_slot_free=%d\n"
        "  Pacing: catch_up=%d calls=%llu max_gap_us=%llu max_due_lag_us=%llu rebases=%llu rebased_periods=%llu\n"
        "  Source: queue_deferrals=%llu read_calls=%llu pcm_bytes=%llu catch_up_aus=%llu burst_max=%llu\n"
        "  Work timing (us): pcm_read_max=%llu pcm_read_ge_1ms=%llu encode_max=%llu enqueue_max=%llu callback_max=%llu\n"
        "  Clock: phase=%u stop_reason=%u stop_media_age_us=%llu stop_host_queue=%zu progress_frames=%lld\n",
        config.codec_type,config.codec_priority,config.sample_rate,config.bits_per_sample,config.channel_mode,
        static_cast<unsigned long long>(status.generation),status.active,status.failed,status.bitrate,
        static_cast<unsigned long long>(status.packets),static_cast<unsigned long long>(status.underflows),
        static_cast<unsigned long long>(status.host_discards),
        prepared.load(),enabled.load(),poisoned.load(),published.load(),initial_slot_free.load(),
        kPixel17CatchUpExperiment,
        static_cast<unsigned long long>(status.send_calls),static_cast<unsigned long long>(status.max_gap_us),
        static_cast<unsigned long long>(status.max_due_lag_us),static_cast<unsigned long long>(status.clock_rebases),
        static_cast<unsigned long long>(status.rebased_periods),static_cast<unsigned long long>(status.queue_deferrals),
        static_cast<unsigned long long>(status.pcm_read_calls),static_cast<unsigned long long>(status.pcm_read_bytes),
        static_cast<unsigned long long>(status.catch_up_aus),static_cast<unsigned long long>(status.burst_max),
        static_cast<unsigned long long>(status.pcm_read_max_us),static_cast<unsigned long long>(status.pcm_read_slow_calls),
        static_cast<unsigned long long>(status.encode_max_us),static_cast<unsigned long long>(status.enqueue_max_us),
        static_cast<unsigned long long>(status.callback_max_us),
        static_cast<unsigned>(clock.phase),static_cast<unsigned>(clock.stop_reason),
        static_cast<unsigned long long>(clock.stop_media_age_us),clock.stop_host_queue_length,
        static_cast<long long>(clock.signed_progress_frames));
    dprintf(fd,"  Feeding: resets_since_init=%llu primer_aus_since_init=%llu primer_remaining=%u read_calls_since_reset=%llu pcm_bytes_since_reset=%llu\n"
        "  PCM read results since init: zero=%llu short_nonzero=%llu recovery_deferrals=%llu budget_deferrals=%llu catch_up_expirations=%llu shortage_expirations=%llu shortage_expired_aus=%llu\n"
        "  PCM read duration counts since init (us <100,<500,<1000,<5000,<10000,<20000,>=20000; valid clocks only): %llu,%llu,%llu,%llu,%llu,%llu,%llu\n",
        static_cast<unsigned long long>(status.feeding_resets),static_cast<unsigned long long>(status.primer_aus),
        status.primer_remaining,static_cast<unsigned long long>(status.feeding_read_calls),
        static_cast<unsigned long long>(status.feeding_read_bytes),static_cast<unsigned long long>(status.pcm_zero_reads),
        static_cast<unsigned long long>(status.pcm_short_reads),
        static_cast<unsigned long long>(status.pcm_recovery_deferrals),
        static_cast<unsigned long long>(status.pcm_budget_deferrals),
        static_cast<unsigned long long>(status.pcm_catch_up_expirations),
        static_cast<unsigned long long>(status.pcm_shortage_expirations),
        static_cast<unsigned long long>(status.pcm_shortage_expired_aus),
        static_cast<unsigned long long>(status.pcm_read_duration_counts[0]),static_cast<unsigned long long>(status.pcm_read_duration_counts[1]),
        static_cast<unsigned long long>(status.pcm_read_duration_counts[2]),static_cast<unsigned long long>(status.pcm_read_duration_counts[3]),
        static_cast<unsigned long long>(status.pcm_read_duration_counts[4]),static_cast<unsigned long long>(status.pcm_read_duration_counts[5]),
        static_cast<unsigned long long>(status.pcm_read_duration_counts[6]));
    const auto pcm_recovery = pcm_recovery_counters.snapshot();
    dprintf(fd,"  Native PCM recovery since Bluetooth process start: bound=%d completed_calls=%llu bytes=%llu full=%llu partial=%llu data_empty=%llu\n"
        "    Rejects: argument_or_ticket=%llu lifetime_busy=%llu lifecycle_or_feed=%llu native_mutex_busy=%llu native_mutex_error=%llu inactive_session=%llu invalid_queue=%llu\n"
        "    last_valid_queue: capacity_bytes=%llu available_bytes=%llu staged_bytes=%llu (before read; zero until observed)\n",
        pcm_recovery.bound,static_cast<unsigned long long>(pcm_recovery.completed_calls),
        static_cast<unsigned long long>(pcm_recovery.returned_bytes),static_cast<unsigned long long>(pcm_recovery.full),
        static_cast<unsigned long long>(pcm_recovery.partial),static_cast<unsigned long long>(pcm_recovery.data_empty),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::ArgumentOrTicket)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::LifetimeBusy)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::LifecycleOrFeed)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::NativeMutexBusy)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::NativeMutexError)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::InactiveSession)]),
        static_cast<unsigned long long>(pcm_recovery.rejected[static_cast<size_t>(PixelPcmRecoveryReject::InvalidQueue)]),
        static_cast<unsigned long long>(pcm_recovery.queue_capacity_bytes),
        static_cast<unsigned long long>(pcm_recovery.queue_available_bytes),
        static_cast<unsigned long long>(pcm_recovery.staged_bytes));
    // Copy first; formatting and fd writes must never hold the encoder mutex.
    const auto events = encoder_events();
    dprintf(fd,"  Recent callback anomalies: callbacks=%llu spans=%zu overwritten_spans=%llu (CLOCK_BOOTTIME us; oldest first)\n"
        "    flags(hex): 1=underflow 2=recovery_deferred 4=work_budget 8=catch_up_expired 10=queue_full 20=host_discard "
        "40=read_ge_10ms 80=work_ge_10ms 100=late 200=deadline_rebased 400=encoder_failed 800=empty_output 1000=invalid_clock 2000=shortage_expired\n",
        static_cast<unsigned long long>(events.anomalous_callbacks),events.count,
        static_cast<unsigned long long>(events.overwritten_spans));
    for(size_t i=0;i<events.count;++i) {
        const auto& event = events.events[i];
        dprintf(fd,"    first_us=%llu last_us=%llu generation=%llu callbacks=%llu flags=0x%x packets=%llu..%llu "
            "max_gap_us=%llu max_due_lag_us=%llu read_max_us=%llu work_max_us=%llu\n",
            static_cast<unsigned long long>(event.first_us),static_cast<unsigned long long>(event.last_us),
            static_cast<unsigned long long>(event.generation),static_cast<unsigned long long>(event.callbacks),event.flags,
            static_cast<unsigned long long>(event.packet_begin),static_cast<unsigned long long>(event.packet_end),
            static_cast<unsigned long long>(event.callback_gap_us),static_cast<unsigned long long>(event.due_lag_us),
            static_cast<unsigned long long>(event.read_max_us),static_cast<unsigned long long>(event.work_max_us));
        dprintf(fd,"      reads_ordinary=%llu reads_recovery=%llu requested_bytes=%llu returned_bytes=%llu "
            "max_host_queue_entry=%llu partial_bytes=%u..%u staged_au_bytes=%u..%u au=%u..%u sample_timestamp=%u..%u "
            "primer=%u..%u clock_phase=%u interval_tenths=%u\n",
            static_cast<unsigned long long>(event.ordinary_reads),static_cast<unsigned long long>(event.recovery_reads),
            static_cast<unsigned long long>(event.requested_bytes),static_cast<unsigned long long>(event.returned_bytes),
            static_cast<unsigned long long>(event.host_queue),event.partial_begin,event.partial_end,
            event.staged_begin,event.staged_end,static_cast<unsigned>(event.au_begin),static_cast<unsigned>(event.au_end),
            event.timestamp_begin,event.timestamp_end,static_cast<unsigned>(event.primer_begin),
            static_cast<unsigned>(event.primer_end),event.clock_phase,event.interval_tenths);
    }
    const auto& continuity = status.continuity;
    dprintf(fd,"  Feeding continuity (us): last_media=%llu max_gap=%llu max_gap_end=%llu last_underflow=%llu "
        "underflow_read=%llu underflow_due_lag=%llu underflow_next_due=%llu underflow_run=%llu max_underflow_run=%llu\n",
        static_cast<unsigned long long>(continuity.last_media_us),static_cast<unsigned long long>(continuity.max_gap_us),
        static_cast<unsigned long long>(continuity.max_gap_end_us),static_cast<unsigned long long>(continuity.last_underflow_us),
        static_cast<unsigned long long>(continuity.last_underflow_read_us),
        static_cast<unsigned long long>(continuity.last_underflow_due_lag_us),
        static_cast<unsigned long long>(continuity.last_underflow_next_due_us),
        static_cast<unsigned long long>(continuity.underflow_run),static_cast<unsigned long long>(continuity.max_underflow_run));
    const auto negotiation=pixel17_codec_negotiation_status(codec);
    dprintf(fd,"  Negotiation object-lifetime: config_calls=%llu peer_calls=%llu rejects=",
        static_cast<unsigned long long>(negotiation.config_calls),static_cast<unsigned long long>(negotiation.peer_calls));
    for(size_t i=1;i<static_cast<size_t>(Pixel17NegotiationReject::Count);++i)
        dprintf(fd,"%s%s:%llu",i==1 ? "" : ",",pixel17_negotiation_reject_name(static_cast<Pixel17NegotiationReject>(i)),
            static_cast<unsigned long long>(negotiation.rejected[i]));
    dprintf(fd,"\n  Last negotiation reject: reason=%s operation=%s capability=%d boottime_ns=%llu hints_known=%d source_index=%d source_priority=%d\n",
        pixel17_negotiation_reject_name(negotiation.last_reason),negotiation.last_peer_update ? "peer" : "config",
        negotiation.last_capability,static_cast<unsigned long long>(negotiation.last_boottime_ns),negotiation.hints_known,
        negotiation.source_index,negotiation.source_priority);
    if(negotiation.hints_known) {
        for(const auto* hint:{&negotiation.user,&negotiation.audio})
            dprintf(fd,"    %s: type=%d priority=%d rate_mask=%u bits_mask=%u channels_mask=%u specific_nonzero_mask=%u\n",
                hint==&negotiation.user ? "user" : "audio",hint->type,hint->priority,hint->rate,hint->bits,hint->channels,
                static_cast<unsigned>(hint->specific_nonzero));
    }
    dprintf(fd,"    peer_cie_bytes=%zu hex=",negotiation.peer_bytes);
    for(size_t i=0;i<negotiation.peer_bytes;++i) dprintf(fd,"%02x",static_cast<unsigned>(negotiation.peer[i]));
    dprintf(fd,"\n");
}
struct Hook { const char* name; void* replacement; void** original; void* target=nullptr; };
bool transaction(const Image& image,Hook* hooks,size_t count,RuntimeHook install,RuntimeUnhook remove) {
    if(!count || count>24 || !install || !remove) return false;
    ResolvedHook resolved[24]{};
    for(size_t i=0;i<count;++i) {
        auto& h=hooks[i]; h.target=image.function(h.name);
        if(!h.target || !h.replacement || !h.original || *h.original) return false;
        for(size_t j=0;j<i;++j) if(hooks[j].target==h.target || hooks[j].original==h.original) return false;
        resolved[i]={h.target,h.replacement,h.original};
    }
    const bool ok=hook_transaction(resolved,count,install,remove);
    if(!ok) poisoned.store(true);
    return ok;
}
#if LIBREPODS_HEARING_BENCH
#include "pixel17_volume.inc"
#endif
// These offsets belong to the exact image checked by verified_mustang_image().
constexpr uint64_t kPcmSourceState = 0xf3eb29;
constexpr uint64_t kPcmActiveClient = 0xf50d88;
constexpr size_t kPcmMutex = 0x8;
constexpr size_t kPcmProvider = 0x30;
constexpr size_t kPcmSessionStarted = 0x50;
constexpr size_t kPcmQueue = 0x58;
constexpr size_t kPcmStaging = 0x60;
constexpr size_t kPcmStagingSize = 0x3c60;
constexpr size_t kPcmStagingCapacity = kPcmStagingSize - kPcmStaging;
constexpr size_t kPcmFrameBytes = 2 * (kPixel17PcmBits / 8);

struct PcmFeed {
    std::mutex lifetime;
    unsigned changing = 0;
    uint64_t generation = 1;
    const uint8_t* source_state = nullptr;
    void* const* client = nullptr;
    ReadPcm source = nullptr;
    void (*account)(void*, size_t) = nullptr;
} pcm_feed;

struct PcmTicket {
    void* client = nullptr;
    uint64_t generation = 0;
};
thread_local PcmTicket pcm_ticket;
thread_local bool in_pcm_source = false;

struct PcmFeedChange {
    PcmFeedChange() {
        std::lock_guard lock(pcm_feed.lifetime);
        ++pcm_feed.changing;
        ++pcm_feed.generation;
    }
    ~PcmFeedChange() {
        std::lock_guard lock(pcm_feed.lifetime);
        --pcm_feed.changing;
    }
};

enum PcmHook { PcmSource, PcmClientRead, PcmInit, PcmCleanup, PcmSetup,
    PcmStart, PcmEnd, PcmRenew, PcmSuspend, PcmFlush, PcmHookCount };
void* pcm_original[PcmHookCount]{};
template<PcmHook hook, typename Result, typename... Args>
Result change_pcm_feed(Args... args) {
    PcmFeedChange changing;
    return reinterpret_cast<Result (*)(Args...)>(pcm_original[hook])(args...);
}

uint32_t observe_pcm_source(uint8_t* out, uint32_t bytes) {
    pcm_ticket = {};
    in_pcm_source = true;
    const auto count = reinterpret_cast<ReadPcm>(pcm_original[PcmSource])(out, bytes);
    in_pcm_source = false;
    return count;
}

size_t observe_pcm_client(void* client, uint8_t* out, size_t bytes) {
    if (in_pcm_source) {
        std::unique_lock lock(pcm_feed.lifetime, std::try_to_lock);
        if (lock && !pcm_feed.changing && client && client == *pcm_feed.client)
            pcm_ticket = {client, pcm_feed.generation};
    }
    return reinterpret_cast<size_t (*)(void*, uint8_t*, size_t)>(pcm_original[PcmClientRead])(client, out, bytes);
}

uint32_t try_pixel_pcm(ReadPcm source, uint8_t* out, uint32_t bytes) {
    if (source != pcm_feed.source || !out || bytes < kPcmFrameBytes || !pcm_ticket.client)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::ArgumentOrTicket);
    std::unique_lock owner(pcm_feed.lifetime, std::try_to_lock);
    if (!owner) return pcm_recovery_counters.reject(PixelPcmRecoveryReject::LifetimeBusy);
    if (pcm_feed.changing || pcm_ticket.generation != pcm_feed.generation ||
        pcm_ticket.client != *pcm_feed.client || __atomic_load_n(pcm_feed.source_state, __ATOMIC_RELAXED) != 1)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::LifecycleOrFeed);
    auto* client = static_cast<uint8_t*>(pcm_ticket.client);
    auto& mutex = *reinterpret_cast<pthread_mutex_t*>(client + kPcmMutex);
    const auto locked = pthread_mutex_trylock(&mutex);
    if (locked != 0)
        return pcm_recovery_counters.reject(locked == EBUSY ? PixelPcmRecoveryReject::NativeMutexBusy :
            PixelPcmRecoveryReject::NativeMutexError);
    // The verified libc++ mutex contains the bionic mutex at offset zero.
    struct Unlock { pthread_mutex_t* mutex; ~Unlock() { pthread_mutex_unlock(mutex); } } native_lock{&mutex};
    auto* queue = field<void*>(client, kPcmQueue);
    auto* stream = field<void*>(client, 0x3c70);
    if (!field<void*>(client, kPcmProvider) || field<uint8_t>(client, kPcmSessionStarted) != 1 ||
        !stream) return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InactiveSession);
    if (!queue) return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InvalidQueue);
    const auto* descriptor = field<void*>(queue, 0);
    const auto* buffer = field<const uint8_t*>(queue, 0x8);
    auto* read_cursor = field<uint64_t*>(queue, 0x10);
    const auto* write_cursor = field<const uint64_t*>(queue, 0x18);
    if (!descriptor || !buffer || !read_cursor || !write_cursor || field<uint32_t>(descriptor, 0x20) != 1)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InvalidQueue);
    const auto grantors = field<uintptr_t>(descriptor, 0);
    const auto grantors_end = field<uintptr_t>(descriptor, 8);
    if (!grantors || grantors_end < grantors || grantors_end - grantors < 3 * 24)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InvalidQueue);
    // The third grantor's extent is the byte capacity. Follow the shipped
    // consumer's acquire of the writer index and release of the reader index.
    const auto capacity = field<size_t>(reinterpret_cast<const void*>(grantors), 0x40);
    const auto written = __atomic_load_n(write_cursor, __ATOMIC_ACQUIRE);
    const auto consumed = __atomic_load_n(read_cursor, __ATOMIC_RELAXED);
    if (!capacity || written < consumed || written - consumed > capacity)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InvalidQueue);
    size_t staged = field<size_t>(client, kPcmStagingSize);
    if (staged > kPcmStagingCapacity || written - consumed > SIZE_MAX - staged)
        return pcm_recovery_counters.reject(PixelPcmRecoveryReject::InvalidQueue);
    pcm_recovery_counters.observe_queue(capacity, written - consumed, staged);
    const auto count = drain_pixel_pcm(out, bytes, kPcmFrameBytes, client + kPcmStaging,
        staged, written - consumed, [&](uint8_t* output, size_t size) {
            copy_pixel_pcm_ring(output, buffer, capacity, consumed, size);
            __atomic_store_n(read_cursor, consumed + size, __ATOMIC_RELEASE);
            return true;
        });
    if (!count) return pcm_recovery_counters.read(0, bytes);
    std::memcpy(client + kPcmStagingSize, &staged, sizeof(staged));
    pcm_feed.account(stream, count);
    return pcm_recovery_counters.read(static_cast<uint32_t>(count), bytes);
}

bool prepare_pcm_recovery(const Image& image, RuntimeHook install, RuntimeUnhook remove) {
    const Hook hooks[] = {
        {"_ZL30btif_a2dp_source_read_callbackPhj", reinterpret_cast<void*>(observe_pcm_source), &pcm_original[PcmSource]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface13ReadAudioDataEPhm",
            reinterpret_cast<void*>(observe_pcm_client), &pcm_original[PcmClientRead]},
        {"_ZN9bluetooth5audio4aidl4a2dp4initEPNS_6common17MessageLoopThreadEPKNS0_4a2dp15StreamCallbacksEbbRKNSt3__16vectorI24btav_a2dp_codec_config_tNSA_9allocatorISC_EEEE",
            reinterpret_cast<void*>(change_pcm_feed<PcmInit, bool, void*, const void*, bool, bool, const void*>), &pcm_original[PcmInit]},
        {"_ZN9bluetooth5audio4aidl4a2dp7cleanupEv", reinterpret_cast<void*>(change_pcm_feed<PcmCleanup, void>), &pcm_original[PcmCleanup]},
        {"_ZN9bluetooth5audio4aidl4a2dp11setup_codecERKNS0_4a2dp24ahal_codec_configurationE",
            reinterpret_cast<void*>(change_pcm_feed<PcmSetup, bool, const void*>), &pcm_original[PcmSetup]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface12StartSessionEv",
            reinterpret_cast<void*>(change_pcm_feed<PcmStart, int, void*>), &pcm_original[PcmStart]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface10EndSessionEv",
            reinterpret_cast<void*>(change_pcm_feed<PcmEnd, int, void*>), &pcm_original[PcmEnd]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface28RenewAudioProviderAndSessionEv",
            reinterpret_cast<void*>(change_pcm_feed<PcmRenew, void, void*>), &pcm_original[PcmRenew]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface15StreamSuspendedERKNS0_4a2dp6StatusE",
            reinterpret_cast<void*>(change_pcm_feed<PcmSuspend, void, void*, const void*>), &pcm_original[PcmSuspend]},
        {"_ZN9bluetooth5audio4aidl4a2dp29BluetoothAudioClientInterface14FlushAudioDataEv",
            reinterpret_cast<void*>(change_pcm_feed<PcmFlush, void, void*>), &pcm_original[PcmFlush]},
    };
    static_assert(sizeof(hooks)/sizeof(hooks[0]) == PcmHookCount);
    ResolvedHook resolved[PcmHookCount]{};
    for (size_t i = 0; i < PcmHookCount; ++i) {
        auto* fn = image.function(hooks[i].name);
        if (!fn) {
            __android_log_print(ANDROID_LOG_INFO, "LibrePodsELD", "Pixel17: PCM recovery context rejected: %s", hooks[i].name);
            return false;
        }
        resolved[i] = {fn, hooks[i].replacement, hooks[i].original};
    }
    pcm_feed.source = reinterpret_cast<ReadPcm>(resolved[PcmSource].target);
    pcm_feed.source_state = static_cast<const uint8_t*>(image.writable(kPcmSourceState, 1));
    pcm_feed.client = static_cast<void* const*>(image.writable(kPcmActiveClient, sizeof(void*)));
    const auto* checked_available = image.function(
        "_ZNK7android16MessageQueueBaseINS_17BackendTypesStore24AidlMQDescriptorShimTypeEaLNS_8hardware8MQFlavorE1EE20availableToReadBytesEv");
    const auto* checked_read = image.function(
        "_ZN7android16MessageQueueBaseINS_17BackendTypesStore24AidlMQDescriptorShimTypeEaLNS_8hardware8MQFlavorE1EE4readEPam");
    // The shipped A2DP method shares its presentation-counter helper with HearingAidTransport.
    // This local helper name occurs twice. Use the call target at ReadAudioData + 0x17c.
    pcm_feed.account = reinterpret_cast<decltype(pcm_feed.account)>(image.function(ImageSymbol{0x893ee0, 0x28}));
    if (!pcm_feed.source_state || !pcm_feed.client || !checked_available || !checked_read || !pcm_feed.account) {
        __android_log_print(ANDROID_LOG_INFO, "LibrePodsELD",
            "Pixel17: PCM recovery image data state=%d client=%d available=%d read=%d counter=%d",
            pcm_feed.source_state != nullptr, pcm_feed.client != nullptr, checked_available != nullptr,
            checked_read != nullptr, pcm_feed.account != nullptr);
        return false;
    }
    const bool installed = hook_transaction(resolved, PcmHookCount, install, remove);
    if (!installed) log("PCM recovery hook transaction failed");
    return installed;
}
#if LIBREPODS_SHORT_MOTION_TRIAL
using SetDiRecord = uint16_t (*)(const tSDP_DI_RECORD*, uint32_t*);
using AddSdpAttribute = bool (*)(uint32_t, uint16_t, uint8_t, uint32_t, uint8_t*);
void* original_set_di_record = nullptr;
AddSdpAttribute add_sdp_attribute = nullptr;
std::atomic<bool> short_motion_hook_ready{false};
std::atomic<bool> short_motion_published{false};

uint16_t set_di_record(const tSDP_DI_RECORD* info, uint32_t* handle) {
    const auto status = reinterpret_cast<SetDiRecord>(original_set_di_record)(info, handle);
    if (short_motion_hook_ready.load() && status == 0 && info && info->primary_record) {
        // 9B47 uses bit 3 of the low uint32 of the big-endian A001 peer value.
        uint8_t short_motion[8]{0, 0, 0, 0, 0, 0, 0, 8};
        const bool apple = info->vendor == 0x004c && info->vendor_id_source == 1 && handle && *handle;
        const bool ok = apple && add_sdp_attribute(*handle, 0xa001, 1, sizeof(short_motion), short_motion);
        short_motion_published.store(ok);
        if (apple) log(ok ? "SDP short motion: published A001 bit 3" : "SDP short motion: A001 registration failed");
    }
    return status;
}

void prepare_short_motion(const Image& image, RuntimeHook install, RuntimeUnhook remove) {
    char mode[PROP_VALUE_MAX]{};
    if (__system_property_get("log.tag.LibrePodsShortMotion", mode) > 0 && !std::strcmp(mode, "off")) return;
    add_sdp_attribute = reinterpret_cast<AddSdpAttribute>(image.function("_Z16SDP_AddAttributejthjPh"));
    const ResolvedHook hook{image.function("_Z20SDP_SetLocalDiRecordPK15t_sdp_di_recordPj"),
                            reinterpret_cast<void*>(set_di_record), &original_set_di_record};
    if (!add_sdp_attribute || !hook_transaction(&hook, 1, install, remove)) {
        log("SDP short motion: registration hook unavailable");
        return;
    }
    short_motion_hook_ready.store(true);
}
#endif
#endif
}

bool pixel17_short_motion_published() {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK) && LIBREPODS_SHORT_MOTION_TRIAL
    return short_motion_published.load();
#else
    return false;
#endif
}
bool pixel17_media_timing_available() {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    return media_timing_installed.load(std::memory_order_acquire);
#else
    return false;
#endif
}
Pixel17MediaGap pixel17_media_gap(const Pixel17GameHostState& route) {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    if (pixel17_media_timing_available()) {
        std::lock_guard<std::mutex> lock(media_timing_mutex);
        return media_timing.peak(route, boottime_us());
    }
#else
    (void)route;
#endif
    return {};
}

#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
bool pixel17_rtp_ready() noexcept {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    return rtp_installed.load(std::memory_order_acquire) && !quarantined();
#else
    return false;
#endif
}
void pixel17_rtp_stamp(PacketHeader* packet, uint16_t skip, uint64_t generation, bool warm) noexcept {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    if (!rtp_installed.load(std::memory_order_acquire) || !packet || !generation || generation > UINT32_MAX ||
        packet->offset != pixel17_rtp::au_offset || packet->layer_specific != 1 ||
        packet->len <= kAuHeaderSize || packet->len > kAuHeaderSize + kMaximumAu) return;
    const auto phase = warm ? pixel17_rtp::Phase::QueuedWarm : pixel17_rtp::Phase::Queued;
    pixel17_rtp::write_tag(packet, {static_cast<uint32_t>(generation), skip, phase}, rtp_cookie);
    ++rtp_stamped;
#else
    (void)packet; (void)skip; (void)generation; (void)warm;
#endif
}
#endif

bool pixel17_runtime_prepare(void* module,RuntimeHook install,RuntimeUnhook remove,void (*registered)()) {
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    if(prepared.load() || poisoned.load() || !module || !registered) return false;
    try {
        Image image; Pixel17Contract contract;
        if(!image.open(module) || !pixel17_contract(image.symbols,&contract) || !pixel17_wire_contract(image.symbols)) {
            log("image/semantic ABI contract rejected"); return false;
        }
        const char* contexts[]={kPixel17Init,kPixel17CacheInit,
            "_ZN15A2dpCodecConfigC2E23btav_a2dp_codec_index_tN9bluetooth4a2dp7CodecIdERKNSt3__112basic_stringIcNS4_11char_traitsIcEENS4_9allocatorIcEEEE26btav_a2dp_codec_priority_t",
            "_ZN9bluetooth5audio4aidl4a2dp11setup_codecERKNS0_4a2dp24ahal_codec_configurationE",
            "_ZN9bluetooth5audio4aidl4a2dp5codec24getHalCodecConfigurationERKNS0_4a2dp24ahal_codec_configurationEPN4aidl7android8hardware9bluetooth5audio18CodecConfigurationE",
            "_ZN9bluetooth5audio4aidl4a2dp5codec22getHalPcmConfigurationERKNS0_4a2dp24ahal_codec_configurationEPN4aidl7android8hardware9bluetooth5audio16PcmConfigurationE"};
        for(const auto* name:contexts) if(!image.function(name)) { log("software route/read instruction context rejected"); return false; }
        size_t vtable_count=0; const auto* vtable_contexts=pixel17_vtable_context_names(&vtable_count);
        if(!vtable_contexts || !vtable_count || vtable_count>32) return false;
        for(size_t i=0;i<vtable_count;++i) if(!image.function(vtable_contexts[i])) {
            log("native virtual consumer instruction context rejected"); return false;
        }
        size_t wire_count=0; const auto* wire_contexts=pixel17_wire_contract_symbols(&wire_count);
        if(!wire_contexts || !wire_count || wire_count>32) return false;
        for(size_t i=0;i<wire_count;++i) if(!image.function(wire_contexts[i])) {
            log("native wire/encoder consumer instruction context rejected"); return false;
        }
        size_t lifecycle_count=0; const auto* lifecycle_contexts=pixel17_lifecycle_context_names(&lifecycle_count);
        if(!lifecycle_contexts || !lifecycle_count || lifecycle_count>16) return false;
        for(size_t i=0;i<lifecycle_count;++i) if(!image.function(lifecycle_contexts[i])) {
            log("native registry lifecycle instruction context rejected"); return false;
        }
        native_allocate=reinterpret_cast<Allocate>(image.function(kPixel17Allocate));
        native_release=reinterpret_cast<void (*)(void*,size_t)>(image.function(kPixel17Release));
        construct=reinterpret_cast<void (*)(void*,int32_t)>(image.function(kPixel17AacCtor));
        if(contract.config_size==80) {
            hardware_manager=reinterpret_cast<decltype(hardware_manager)>(image.function(kPixel17HardwareManager));
            hardware_supports=reinterpret_cast<decltype(hardware_supports)>(image.function(kPixel17HardwareSupports));
            if(!hardware_manager || !hardware_supports) return false;
            provider=current_provider;
        } else {
            if(!image.function("_ZNK9bluetooth5audio4aidl4a2dp12ProviderInfo13SupportsCodecE23btav_a2dp_codec_index_t")) return false;
            provider=reinterpret_cast<bool (*)(int32_t)>(image.function(kPixel17Provider));
        }
        active_peer=reinterpret_cast<Peer (*)(void*)>(image.function(kPixel17ActivePeer));
        packet_allocate=reinterpret_cast<void* (*)(size_t)>(image.function("_Z10osi_mallocm"));
        packet_release=reinterpret_cast<void (*)(void*)>(image.function("_Z8osi_freePv"));
        auto lock=reinterpret_cast<void (*)(void*)>(image.function(kPixel17Lock));
        auto unlock=reinterpret_cast<void (*)(void*)>(image.function(kPixel17Unlock));
        auto assign=reinterpret_cast<void* (*)(void*,const char*,size_t)>(image.function(kPixel17Assign));
        auto balance=reinterpret_cast<void (*)(void*,void*) noexcept>(image.function(kPixel17Balance));
        if(!native_allocate || !native_release || !construct || !provider || !active_peer ||
           !packet_allocate || !packet_release || !lock || !unlock || !assign || !balance) {
            log("complete native binding contexts rejected"); return false;
        }
        const auto* table=probe(image,contract.config_size);
        if(!table || !pixel17_codec_prepare({allocate,release,construct,table,lock,unlock,assign,debug_codec,contract.config_size})) {
            log("AAC host object ABI probe failed"); return false;
        }
        const auto api=eld_owned_fdk_api();
        EldFdkEncoder* test=nullptr; EldFdkConfig config{};
        if(eld_fdk_open(&api,256000,&test,&config)!=ELD_FDK_OK) { log("owned encoder preflight rejected"); return false; }
        static_assert(sizeof(EldOwnedPcm)*8 == kPixel17PcmBits);
        EldOwnedPcm silence[960]{}; uint8_t access_unit[321]{}; size_t bytes=0;
        const auto encoded=eld_owned_fdk_encode(test,silence,480,access_unit,sizeof(access_unit),&bytes);
        eld_fdk_close(&test);
        if(encoded!=ELD_FDK_OK || config.sample_rate!=48000 || config.channels!=2 ||
           config.frame_samples!=480 || config.pcm_sample_bytes!=kPixel17PcmBits/8) { log("owned PCM/ELD contract rejected"); return false; }
        EncoderHost encoder{api,packet_allocate,packet_release,encoder_failed,actual_peer,pixel17_codec_info,peer_mtu,
            kPixel17CatchUpExperiment,boottime_us,pixel17_game_clock_opportunity,kPixel17PcmBits/8};
        char device[PROP_VALUE_MAX]{};
        const bool verified_profile=__system_property_get("ro.product.device",device)>0 &&
            !std::strcmp(device,"mustang") && verified_mustang_image(image);
        char pcm_recovery[PROP_VALUE_MAX]{};
        __system_property_get("log.tag.LibrePodsPcmRecovery", pcm_recovery);
        if (verified_profile && std::strcmp(pcm_recovery, "off") != 0) {
            if (prepare_pcm_recovery(image, install, remove)) {
                encoder.try_read_pcm = try_pixel_pcm;
                log("nonblocking PCM recovery bound");
            } else {
                log("nonblocking PCM recovery binding rejected");
                if (std::any_of(std::begin(pcm_original), std::end(pcm_original), [](const auto* original) {
                    return original != nullptr;
                })) return false;
            }
        }
        encoder.compact_silence_primer = true;
        encoder.wait_until_us = wait_until_boottime_us;
#if LIBREPODS_PACKET_PAIR_TRIAL
        encoder.pair_frames = pair_frames;
#endif
        if(!encoder_prepare(encoder) || !pixel17_wire_prepare({wire_active,quarantined,selected_encoder,5})) return false;
        if (encoder.try_read_pcm) pcm_recovery_counters.set_bound();
        registries={allocate,release,lock,unlock,balance,readable,provider,contract.config_size==80?11:7};
        // Actual trampoline addresses are populated transactionally before any Bluetooth init executes.
        // Cohort callbacks dereference the stable pointer slots, never a replacement entry point.
        on_registered=registered;
        size_t count=0; const auto* specs=pixel17_wire_hook_specs(&count);
        if(!specs || count>22) return false;
        Hook hooks[24]{};
        for(size_t i=0;i<count;++i) hooks[i]={specs[i].symbol,specs[i].replacement,specs[i].original};
        hooks[count++]={kPixel17CacheInit,reinterpret_cast<void*>(cache_init),&original_cache};
        hooks[count++]={kPixel17Init,reinterpret_cast<void*>(codec_init),&original_init};
        // Allocate the controller before arming hooks. A preparation allocation failure leaves no detours.
        // Originals are forwarded via stable trampoline slots populated by the hook transaction.
        cohort=std::make_unique<Pixel17Cohort>(contract.registry_count,Pixel17CohortBindings{
            nullptr,forward_cache,forward_init,admitted,commit,completed,invalidated,
            lock_registry,unlock_registry});
        if(!cohort->valid() || !transaction(image,hooks,count,install,remove)) {
            log("hook transaction rejected; restart required"); return false;
        }
        if(!pixel17_wire_ready()) { pixel17_runtime_quarantine("wire hooks unavailable"); return false; }
        prepared.store(true,std::memory_order_release);
#if LIBREPODS_SHORT_MOTION_TRIAL
        if (verified_profile) prepare_short_motion(image, install, remove);
#endif
        bool game=false;
        try { game=prepare_game(image,install,remove,verified_profile); }
        catch(...) { pixel17_game_runtime_disable(); pixel17_game_host_disable(); }
        log(game ? "optional native Game observation/HCI boundary prepared" :
            "optional native Game boundary unavailable; ELD unchanged");
        if (game && verified_profile)
            log(prepare_media_timing(image, install, remove) ? "Game Mode ACL send timing prepared" :
                "Game Mode ACL send timing unavailable");
#if LIBREPODS_HEARING_BENCH
        if (verified_profile)
            log(prepare_volume(image, install, remove) ? "AVRCP volume observer ready" :
                "AVRCP volume observer unavailable");
#endif
#if defined(LIBREPODS_RTP_TRIAL) && LIBREPODS_RTP_TRIAL
        log(game && prepare_rtp(image, install, remove) ? "RTP sequence trial boundary prepared" :
            "RTP sequence trial boundary unavailable");
#endif
        log("native hooks prepared; waiting for complete codec registry initialization");
        return true;
    } catch(...) { pixel17_runtime_quarantine("native preparation exception"); log("native preparation failed; AAC retained"); return false; }
#else
    (void)module; (void)install; (void)remove; (void)registered;
    return false;
#endif
}
void pixel17_runtime_set_enabled(bool value) {
    if(value && prepared.load() && !poisoned.load()) enabled.store(true);
    else { enabled.store(false); if(published.load()) pixel17_runtime_quarantine("startup enable revoked"); }
}
void pixel17_runtime_initial_slot_free(bool free) {
    initial_slot_free.store(free,std::memory_order_release);
    if(!free && published.load()) pixel17_runtime_quarantine("initial codec slot revoked");
}
void pixel17_runtime_quarantine(const char* reason) {
    const bool already=poisoned.exchange(true);
#if defined(__ANDROID__) && defined(__aarch64__) && defined(ELD_PRIVATE_OWNED_FDK)
    if(!already) __android_log_print(ANDROID_LOG_ERROR,"LibrePodsELD",
        "Pixel17: quarantine reason=%s",reason ? reason : "unknown");
#else
    (void)reason;
#endif
    enabled.store(false); pixel17_codec_quarantine();
    // Keep published carrier identity stable, but report one real-peer route failure so
    // Java's existing generation-aware watchdog can request ordinary AAC recovery.
    if(!already && published.load()) encoder_fail_route();
}
bool pixel17_runtime_registered() { return published.load(std::memory_order_acquire); }
}
