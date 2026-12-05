// SPDX-License-Identifier: GPL-3.0-or-later
#include "pixel17_packet_policy.h"
#include <algorithm>
#include <atomic>
#include <cstring>
#include <utility>
#ifndef ELD_KEEP_GAME_PACKET_BASELINE
#define ELD_KEEP_GAME_PACKET_BASELINE 1
#endif
static_assert(ELD_KEEP_GAME_PACKET_BASELINE==0 || ELD_KEEP_GAME_PACKET_BASELINE==1);

namespace eld {
namespace {
uint16_t le16(const uint8_t* p) { return uint16_t(p[0]) | uint16_t(p[1]) << 8; }
bool peer_valid(const uint8_t* p) {
    uint8_t any=0, all=255;
    for(size_t i=0;i<6;++i) { any|=p[i]; all&=p[i]; }
    return any && all!=255;
}
Pixel17PacketPolicy policy;
Pixel17PacketBindings bindings;
std::atomic<bool> prepared{false};
void* command_original=nullptr;
void* event_original=nullptr;
void* vendor_original=nullptr;
static_assert(sizeof(void*)!=8 || (sizeof(Pixel17VendorReply)==16 && offsetof(Pixel17VendorReply,payload)==8));
template<size_t slot> void vendor_complete(Pixel17VendorReply* reply) {
    auto callback=policy.stock_complete(slot,reply);
    if(callback) callback(reply);
    if(bindings.changed) bindings.changed();
}
template<size_t... slot> constexpr auto vendor_callbacks(std::index_sequence<slot...>) {
    return std::array<Pixel17StockCallback,sizeof...(slot)>{&vendor_complete<slot>...};
}
// The stock callback carries no context. Keep each slot until its own physical
// completion, including after disconnect, so a late reply cannot resolve a new ACL.
void vendor_hook(uint16_t opcode,uint8_t length,uint8_t* payload,Pixel17StockCallback callback) {
    auto forward=reinterpret_cast<decltype(&vendor_hook)>(vendor_original);
    if(!prepared.load(std::memory_order_acquire) || (opcode!=0x57 && opcode!=kPixel17AclPriorityOpcode) ||
       length!=3 || !payload || le16(payload)>0xeff) {
        forward(opcode,length,payload,callback);
        return;
    }
    static constexpr auto callbacks=vendor_callbacks(std::make_index_sequence<kPixel17StockCallbacks>{});
    {
        std::lock_guard<std::recursive_mutex> dispatch(policy.priority_dispatch_mutex());
        const auto slot=policy.stock_begin(le16(payload),payload[2],callback);
        forward(opcode,length,payload,slot<callbacks.size() ? callbacks[slot] : callback);
    }
    if(bindings.changed) bindings.changed();
}
thread_local bool sending=false;
void command_hook(const void* self,uint16_t handle,uint16_t mask) {
    if(prepared.load(std::memory_order_acquire)) policy.command(handle,mask,sending);
    reinterpret_cast<void (*)(const void*,uint16_t,uint16_t)>(command_original)(self,handle,mask);
}
void event_hook(void* self,const void* view) {
    if(prepared.load(std::memory_order_acquire) && view) {
        // Copy only the four relevant, bounded HCI events; retain no native view.
        const auto size=bindings.view_size(view);
        if(size>=2 && size<=13) {
            const auto code=bindings.view_byte(view,0);
            if(code==3 || code==5 || code==0x0f || code==0x1d) {
                uint8_t bytes[13]{};
                for(size_t i=0;i<size;++i) bytes[i]=bindings.view_byte(view,i);
                policy.event(bytes,size);
                if(bindings.changed) bindings.changed();
            }
        }
    }
    reinterpret_cast<void (*)(void*,const void*)>(event_original)(self,view);
}
}
Pixel17PacketPolicy::Link* Pixel17PacketPolicy::link(uint16_t handle) {
    for(auto& l:links_) if(l.epoch && l.handle==handle) return &l;
    return nullptr;
}
uint64_t Pixel17PacketPolicy::acl_epoch(const Pixel17HciOwner& owner) {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto* l=link(owner.acl_handle);
    return l && !std::memcmp(l->peer,owner.peer,6) ? l->epoch : 0;
}
Pixel17StockPriority Pixel17PacketPolicy::stock_priority(const Pixel17HciOwner& owner) {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto* l=link(owner.acl_handle);
    return l && !std::memcmp(l->peer,owner.peer,6) ? l->priority : Pixel17StockPriority{};
}
uint64_t Pixel17PacketPolicy::priority_dispatch(const Pixel17HciOwner& owner) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto* l=link(owner.acl_handle);
    if(!l || std::memcmp(l->peer,owner.peer,6) || l->priority.unknown) return 0;
    if(next_priority_order_==UINT64_MAX) { l->priority.unknown=true; return 0; }
    return ++next_priority_order_;
}
size_t Pixel17PacketPolicy::stock_begin(uint16_t handle,uint8_t value,Pixel17StockCallback callback) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto* l=link(handle);
    if(!l) return stock_requests_.size();
    if(next_priority_order_!=UINT64_MAX) {
        const auto order=++next_priority_order_;
        l->priority.requested=value; l->priority.submitted=order;
        for(size_t i=0;i<stock_requests_.size();++i) if(!stock_requests_[i].serial) {
            stock_requests_[i]={l->epoch,order,handle,value,callback};
            l->priority.pending=true;
            return i;
        }
    }
    l->priority.unknown=true;
    return stock_requests_.size();
}
Pixel17StockCallback Pixel17PacketPolicy::stock_complete(size_t slot,const Pixel17VendorReply* reply) {
    std::lock_guard<std::mutex> lock(mutex_);
    if(slot>=stock_requests_.size() || !stock_requests_[slot].serial) return nullptr;
    const auto request=stock_requests_[slot]; stock_requests_[slot]={};
    auto* l=link(request.handle);
    if(l && l->epoch==request.epoch) {
        auto& p=l->priority;
        p.settled=std::max(p.settled,request.serial);
        if(!reply || reply->opcode!=kPixel17AclPriorityOpcode || reply->length!=1 || !reply->payload) {
            p.unknown=true;
        } else if(!*reply->payload && request.serial>p.accepted) {
            p.accepted=request.serial; p.current=request.value;
        }
        p.pending=std::any_of(stock_requests_.begin(),stock_requests_.end(),
            [&](const StockRequest& remaining) { return remaining.epoch==request.epoch; });
    }
    return request.callback;
}
void Pixel17PacketPolicy::command(uint16_t handle,uint16_t mask,bool owned) {
    std::lock_guard<std::mutex> lock(mutex_);
    // Command Status has no handle: overlapping submissions remain ambiguous.
    // A settled policy on our ACL does not conflict with another device's command.
    if(physical_ || (status_.dirty && !owned && owner_.acl_handle==handle)) {
        poisoned_=true; status_.error=Pixel17HciStatus::UnexpectedStatus; status_.ready=false;
        return;
    }
    physical_=true; pending_handle_=handle; accepted_=false; disconnected_=false;
    owned_=owned && armed_ && owner_.acl_handle==handle && requested_==mask;
    if(owned && !owned_) { poisoned_=true; status_.error=Pixel17HciStatus::UnexpectedStatus; }
    if(owned_) armed_=false;
}
void Pixel17PacketPolicy::event(const uint8_t* p,size_t size) {
    if(!p || size<2 || size!=size_t(p[1])+2) return;
    std::lock_guard<std::mutex> lock(mutex_);
    if(p[0]==3 && size==13 && p[2]==0 && p[11]==1) {
        const auto handle=le16(p+3);
        if(handle>0xeff || !peer_valid(p+5) || next_epoch_==UINT64_MAX) return;
        auto* l=link(handle);
        if(!l) for(auto& slot:links_) if(!slot.epoch) { l=&slot; break; }
        if(!l) return;
        if(epoch_ && owner_.acl_handle==handle) {
            status_.error=Pixel17HciStatus::StaleOwner; status_.ready=false;
            // A new Connection Complete is proof that the old ACL no longer exists.
            status_.dirty=false; status_.pending=false;
        }
        *l={}; l->handle=handle; l->epoch=++next_epoch_;
        l->priority.epoch=l->epoch;
        for(size_t i=0;i<6;++i) l->peer[i]=p[10-i];
        return;
    }
    if(p[0]==5 && size==6 && p[2]==0) {
        const auto handle=le16(p+3);
        if(auto* l=link(handle)) *l={};
        if(physical_ && pending_handle_==handle) {
            // Until its handle-less status arrives, even a disconnected ACL
            // retains the command fence. That status cannot confirm a new send.
            disconnected_=true;
            if(accepted_) physical_=false;
        }
        if(epoch_ && owner_.acl_handle==handle) {
            status_.dirty=false; status_.pending=false; status_.ready=false;
            status_.error=Pixel17HciStatus::StaleOwner;
        }
        return;
    }
    if(p[0]==0x0f && size==6 && le16(p+4)==0x040f && physical_ && !poisoned_) {
        accepted_=p[2]==0;
        if(!accepted_) {
            physical_=false;
            if(owned_) {
                status_.pending=false; status_.ready=false;
                // A rejected command cannot have changed the captured mask.
                status_.dirty=status_.current!=status_.baseline;
                status_.error=Pixel17HciStatus::ControllerError;
            }
        }
        if(disconnected_) physical_=false;
        return;
    }
    if(p[0]!=0x1d || size!=7 || poisoned_) return;
    const auto handle=le16(p+3), mask=le16(p+5);
    auto* l=link(handle);
    if(!l) return;
    const bool completion=physical_ && pending_handle_==handle && accepted_;
    if(p[2]==0 && (!physical_ || completion)) {
        l->mask=mask; l->known=true;
        if(!physical_ && epoch_==l->epoch && status_.known && mask!=status_.current) {
            status_.current=mask; status_.dirty=mask!=status_.baseline;
            status_.ready=false; status_.error=Pixel17HciStatus::UnexpectedStatus;
        }
    }
    if(!completion) return;
    physical_=false;
    if(!owned_) return;
    status_.pending=false; status_.ready=false;
    if(l->epoch!=epoch_ || std::memcmp(l->peer,owner_.peer,6)) {
        status_.error=Pixel17HciStatus::StaleOwner; return;
    }
    if(p[2]) { status_.error=Pixel17HciStatus::ControllerError; return; }
    status_.current=mask; status_.dirty=mask!=status_.baseline;
    if(mask!=requested_) status_.error=Pixel17HciStatus::Malformed;
    else if(status_.error==Pixel17HciStatus::Ok) status_.ready=true;
}
bool Pixel17PacketPolicy::issue(uint16_t mask,uint64_t deadline,void (*send)(uint16_t,uint16_t),
                               std::unique_lock<std::mutex>& lock) {
    if(!send || poisoned_ || physical_) return false;
    requested_=mask; deadline_=deadline; armed_=true;
    status_.pending=true; status_.ready=false; status_.dirty=true;
    const auto handle=owner_.acl_handle;
    lock.unlock(); send(handle,mask); lock.lock();
    if(armed_) {
        // The validated native command observer must witness the exact submission.
        armed_=false; poisoned_=true; status_.error=Pixel17HciStatus::UnexpectedStatus;
        return false;
    }
    return true;
}
bool Pixel17PacketPolicy::begin(const Pixel17HciOwner& owner,uint64_t deadline,uint64_t now,
                               void (*send)(uint16_t,uint16_t)) {
    std::unique_lock<std::mutex> lock(mutex_);
    auto* l=link(owner.acl_handle);
    if(!l || !l->known || poisoned_ || physical_ || status_.dirty || status_.pending ||
       !owner.media_generation || !owner.encoder_generation || !peer_valid(owner.peer) ||
       std::memcmp(l->peer,owner.peer,6) || deadline<=now || deadline-now>1000000) return false;
    owner_=owner; epoch_=l->epoch; status_={};
    status_.known=true; status_.baseline=l->mask; status_.current=l->mask;
    // EDR exclusions have negative polarity: prohibit only 3-DH1/3/5, retaining
    // the controller-confirmed BR/2-Mbit permissions instead of assuming CC18.
    // The default preserves this exact observed mask; it does not skip
    // owner/baseline admission or change receiver timing and encoder settings.
    const auto target=ELD_KEEP_GAME_PACKET_BASELINE ? l->mask : uint16_t(l->mask|0x2204);
    if(target==l->mask) { status_.ready=true; return true; }
    return issue(target,deadline,send,lock);
}
Pixel17PacketRestoreResult Pixel17PacketPolicy::restore(const Pixel17HciOwner& owner,uint64_t deadline,uint64_t now,
                                                       void (*send)(uint16_t,uint16_t)) {
    std::unique_lock<std::mutex> lock(mutex_);
    auto* l=link(owner.acl_handle);
    if(!status_.dirty) return Pixel17PacketRestoreResult::Accepted;
    if(!l || l->epoch!=epoch_ || !pixel17_same_hci_owner(owner_,owner) ||
       poisoned_ || status_.pending || !send || deadline<=now || deadline-now>1000000)
        return Pixel17PacketRestoreResult::Refused;
    if(physical_) return !owned_ && pending_handle_!=owner_.acl_handle
        ? Pixel17PacketRestoreResult::Deferred : Pixel17PacketRestoreResult::Refused;
    return issue(status_.baseline,deadline,send,lock)
        ? Pixel17PacketRestoreResult::Accepted : Pixel17PacketRestoreResult::Refused;
}
Pixel17PacketStatus Pixel17PacketPolicy::status(uint64_t now) {
    std::lock_guard<std::mutex> lock(mutex_);
    if(status_.pending && now>=deadline_) { status_.error=Pixel17HciStatus::Timeout; status_.ready=false; }
    return status_;
}
bool pixel17_packet_prepare(Pixel17PacketBindings b) {
    if(prepared.load() || !b.view_size || !b.view_byte || !b.send || !b.event_name ||
       (std::strcmp(b.event_name,kPixel17PacketEvent) && std::strcmp(b.event_name,kPixel17PacketEventRef))) return false;
    bindings=b; prepared.store(true,std::memory_order_release); return true;
}
const Pixel17WireHookSpec* pixel17_packet_hook_specs(size_t* count) {
    static const Pixel17WireHookSpec hooks[]={
        {kPixel17PacketCommand,reinterpret_cast<void*>(&command_hook),&command_original},
        {bindings.event_name,reinterpret_cast<void*>(&event_hook),&event_original}};
    if(count) *count=2;
    return hooks;
}
Pixel17PacketPolicy& pixel17_packet_policy() { return policy; }
const Pixel17WireHookSpec& pixel17_stock_priority_hook_spec() {
    static const Pixel17WireHookSpec spec{kPixel17VendorCommand,reinterpret_cast<void*>(&vendor_hook),&vendor_original};
    return spec;
}
void pixel17_packet_send(uint16_t handle,uint16_t mask) {
    sending=true; bindings.send(handle,mask); sending=false;
}
}
