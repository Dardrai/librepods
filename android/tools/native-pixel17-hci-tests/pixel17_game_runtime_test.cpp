// SPDX-License-Identifier: GPL-3.0-or-later
#define ELD_HCI_TEST_HELPERS_ONLY
#include "pixel17_hci_test.cpp"
#include "pixel17_game_runtime.h"
#include <functional>
#include <string>
namespace {
constexpr bool keep_flush_baseline=ELD_KEEP_GAME_FLUSH_BASELINE!=0;
constexpr uint16_t target_slots(uint16_t baseline) { return keep_flush_baseline?baseline:96; }
eld::Pixel17GameHostState route;
size_t refreshes=0;
bool refresh_available=true;
std::function<void()> during_refresh;
eld::EncoderClockStatus mock_clock;
uint64_t next_clock=100;
size_t clock_begins=0,clock_cancels=0;
size_t clock_attempts=0, paced_attempts=0;
eld::EncoderClockRejection clock_rejection=eld::EncoderClockRejection::None;
std::function<void()> during_clock_begin;
Pixel17PacketPolicy packet_policy;
std::vector<uint16_t> packet_commands;
bool cancel_packet_send=false;
void send_packet_type(uint16_t handle,uint16_t mask) {
    packet_commands.push_back(mask); packet_policy.command(handle,mask,true);
    if(cancel_packet_send) { cancel_packet_send=false; pixel17_game_cancel_owner(42); }
}
void packet_event(std::initializer_list<uint8_t> bytes) {
    packet_policy.event(bytes.begin(),bytes.size()); pixel17_game_packet_changed();
}
void packet_changed(uint16_t mask) {
    packet_event({0x1d,5,0,uint8_t(route.acl_handle),uint8_t(route.acl_handle>>8),uint8_t(mask),uint8_t(mask>>8)});
}
void init_route() {
    const auto expected=owner();
    std::memcpy(route.peer,expected.peer,6);
    route.media_generation=expected.media_generation;
    route.encoder_generation=expected.encoder_generation;
    route.acl_handle=expected.acl_handle; route.media_cid=0x456;
    route.route_valid=true; route.encoder_ready=true; route.streaming=true;
    route.native_sco=false;
}
Pixel17HciOwner expected() {
    Pixel17HciOwner value;
    std::memcpy(value.peer,route.peer,6);
    value.media_generation=route.media_generation;
    value.encoder_generation=route.encoder_generation;
    value.acl_handle=route.acl_handle;
    return value;
}
}
namespace eld {
EncoderClockStatus encoder_clock_status(bool, EncoderShortageRead*) {
    // Reentrant pure snapshot proves callers never retain RuntimeMutex while
    // entering the real encoder's independent mutex.
    (void)pixel17_game_status();
    return mock_clock;
}
uint64_t encoder_clock_begin(const uint8_t* peer,size_t size,uint64_t generation,
                             uint32_t interval,uint32_t drift) {
    (void)pixel17_game_status(); ++clock_begins;
    assert(peer && size==6 && generation==route.encoder_generation && !std::memcmp(peer,route.peer,6));
    mock_clock={}; mock_clock.serial=++next_clock; mock_clock.encoder_generation=generation;
    std::memcpy(mock_clock.peer,peer,6); mock_clock.phase=EncoderClockPhase::Armed;
    mock_clock.requested_interval_tenths=interval; mock_clock.effective_interval_tenths=10;
    mock_clock.target_drift_ms=drift; mock_clock.started_us=clock_us;
    mock_clock.deadline_us=clock_us+1000000;
    if(during_clock_begin) during_clock_begin();
    return mock_clock.serial;
}
uint64_t encoder_clock_begin_checked(const uint8_t* peer,size_t size,uint64_t generation,
                                     uint32_t interval,uint32_t drift,EncoderClockAdmission* result,bool pace_drain) {
    ++clock_attempts;
    if(pace_drain) { assert(interval==11 && drift<=111); ++paced_attempts; }
    if(result) { *result={}; result->reason=clock_rejection; }
    return clock_rejection==EncoderClockRejection::None ? encoder_clock_begin(peer,size,generation,interval,drift) : 0;
}
bool encoder_clock_cancel(uint64_t serial) {
    (void)pixel17_game_status(); ++clock_cancels;
    if(serial!=mock_clock.serial || (mock_clock.phase!=EncoderClockPhase::Armed &&
        mock_clock.phase!=EncoderClockPhase::Active)) return false;
    mock_clock.phase=EncoderClockPhase::Cancelled; mock_clock.effective_interval_tenths=10; return true;
}
bool pixel17_game_host_is_event_thread() noexcept { return Radio::self && Radio::self->is_main; }
bool pixel17_game_host_refresh_on_event_thread() {
    assert(pixel17_game_host_is_event_thread()); ++refreshes;
    if(during_refresh) during_refresh();
    return refresh_available;
}
Pixel17GameHostState pixel17_game_host_snapshot() { return route; }
void pixel17_game_runtime_tick_for_test();
void pixel17_game_runtime_monitor_for_test();
}
int main(int argc,char** argv) {
    assert(argc==2);
    dispatcher_tests(); decoder_tests(); hci_tests();
    Loop loop; Radio radio; init_route();
    const std::string scenario=argv[1];
    const bool priority=scenario.rfind("priority-",0)==0;
    const bool with_packets=priority || scenario.rfind("packets-",0)==0;
    if(with_packets) {
        const auto o=expected();
        packet_event({3,11,0,uint8_t(o.acl_handle),uint8_t(o.acl_handle>>8),
            o.peer[5],o.peer[4],o.peer[3],o.peer[2],o.peer[1],o.peer[0],1,0});
        if(scenario!="packets-no-baseline") packet_changed((priority && scenario!="priority-media-mask") || scenario=="packets-no-change"?0xee1c:0xcc18);
    }
    const auto bindings=Pixel17MainBindings{&loop,Loop::construct,Loop::post,Loop::destroy,now,nullptr};
    assert(pixel17_game_runtime_prepare(bindings,radio.bindings(),
        with_packets?&packet_policy:nullptr,with_packets?send_packet_type:nullptr,scenario!="packets-unverified-profile"));
    if(priority) assert(pixel17_game_enable_acl_priority());
    assert(!pixel17_game_runtime_prepare(bindings,radio.bindings()));
    const auto submit=[&](Pixel17GameOperation op) {
        return pixel17_game_submit(op,42,expected(),(clock_us+5000000)*1000);
    };
    assert(pixel17_game_status().supported);
    assert(pixel17_game_status().version == 7);
    assert(pixel17_game_refresh()); loop.run(); assert(refreshes==1);
    if(priority) {
        const auto serial=submit(Pixel17GameOperation::Prepare); assert(serial); loop.run();
        const auto tick=[&]{ pixel17_game_runtime_monitor_for_test(); loop.run(); };
        const auto reply=[&](uint8_t status){ radio.reply({0x0e,4,1,0x57,0xfc,status}); loop.run(); };
        const auto sent=[&](uint8_t value){
            assert(radio.command[8]==0x57 && radio.command[9]==0xfc && radio.command[13]==value);
        };
        const auto stock_begin=[&](uint8_t value) {
            const auto slot=packet_policy.stock_begin(expected().acl_handle,value,nullptr);
            assert(slot<kPixel17StockCallbacks); return slot;
        };
        const auto stock_end=[&](size_t slot,uint8_t status=0) {
            Pixel17VendorReply result{kPixel17AclPriorityOpcode,1,&status};
            packet_policy.stock_complete(slot,&result); pixel17_game_packet_changed();
        };
        assert(!pixel17_game_enable_acl_priority());
        radio.reply(read_event(96)); loop.run(); radio.reply(write_event()); loop.run();
        if(scenario=="priority-stock-start-idle") stock_end(stock_begin(0));
        else if(scenario!="priority-stock-missing") stock_end(stock_begin(0xf6));
        radio.reply(read_event(96)); loop.run();
        if(scenario=="priority-stock-start-idle" || scenario=="priority-stock-missing") {
            tick(); assert(radio.transmissions==3 && !pixel17_game_status().holding);
            stock_end(stock_begin(0xf6),0x0c); tick(); assert(radio.transmissions==3);
            stock_end(stock_begin(0xf6)); route.streaming=false;
            tick(); assert(radio.transmissions==3);
            route.streaming=true; tick();
        }
        if(scenario=="priority-media-mask" && !packet_commands.empty()) {
            assert(packet_commands==std::vector<uint16_t>{0xee1c});
            packet_event({0x0f,4,0,1,0x0f,4});
            packet_changed(0xee1c); tick();
        }
        sent(0xf3);
        assert(!pixel17_game_status().holding && pixel17_game_status().restore_pending && radio.transmissions==4);
        if(scenario=="priority-stock-inflight-idle") {
            // Stock idled the ACL after F3 was dispatched, before its success reaches BT main.
            stock_end(stock_begin(0)); reply(0); tick();
            assert(!pixel17_game_status().holding && !pixel17_game_status().restore_pending && radio.transmissions==4);
            pixel17_game_cancel_owner(42); tick(); assert(radio.transmissions==4); return 0;
        }
        if(scenario=="priority-timeout-rejected" || scenario=="priority-timeout-accepted") {
            // Complete is queued on BT main before the timeout, then delivered after the deadline.
            const bool rejected=scenario=="priority-timeout-rejected";
            radio.reply({0x0e,4,1,0x57,0xfc,static_cast<uint8_t>(rejected ? 0x0c : 0)});
            clock_us+=1000001; loop.run(); tick();
            if(rejected) { assert(!pixel17_game_status().restore_pending && radio.transmissions==4); return 0; }
            sent(0xf6); assert(pixel17_game_status().restore_pending);
            reply(0x0c); tick();
            // The late F3 success cannot settle a rejected F6.
            assert(pixel17_game_status().restore_pending && !pixel17_game_status().busy);
            assert(pixel17_game_restore(42,serial)); tick(); sent(0xf6);
            reply(0); tick(); assert(!pixel17_game_status().restore_pending && radio.transmissions==6); return 0;
        }
        if(scenario=="priority-rejected") {
            reply(0x0c);
            assert(!pixel17_game_status().restore_pending && !pixel17_game_status().holding && radio.transmissions==4);
            return 0;
        }
        if(scenario=="priority-cancel-enter" || scenario=="priority-cancel-rejected") {
            pixel17_game_cancel_owner(42); tick();
            assert(radio.transmissions==4 && pixel17_game_status().restore_pending);
            reply(scenario=="priority-cancel-rejected"?0x0c:0); tick();
            if(scenario=="priority-cancel-rejected") {
                assert(radio.transmissions==4 && !pixel17_game_status().restore_pending); return 0;
            }
        } else {
            reply(0);
            assert(pixel17_game_status().holding && pixel17_game_status().restore_pending);
            if(scenario=="priority-stock-unknown") {
                packet_policy.stock_complete(stock_begin(0),nullptr); pixel17_game_packet_changed(); tick();
                const auto state=pixel17_game_status();
                assert(!state.holding && !state.busy && state.restore_pending && state.error==Pixel17HciStatus::Malformed);
                assert(radio.transmissions==4);
                packet_event({5,4,0,uint8_t(route.acl_handle),uint8_t(route.acl_handle>>8),0x13}); tick();
                assert(!pixel17_game_status().restore_pending && radio.transmissions==4); return 0;
            }
            if(scenario=="priority-stock-idle" || scenario=="priority-stock-pending" ||
               scenario=="priority-stock-f6-release" || scenario=="priority-stock-rejected") {
                const auto slot=stock_begin(scenario=="priority-stock-f6-release" ? 0xf6 : 0);
                if(scenario!="priority-stock-pending") stock_end(slot,scenario=="priority-stock-rejected" ? 0x0c : 0);
                assert(pixel17_game_restore(42,serial)); tick();
                if(scenario=="priority-stock-pending") {
                    assert(radio.transmissions==4 && pixel17_game_status().restore_pending);
                    stock_end(slot); tick();
                }
                if(scenario!="priority-stock-rejected") {
                    assert(radio.transmissions==4 && !pixel17_game_status().busy && !pixel17_game_status().restore_pending);
                    return 0;
                }
                sent(0xf6); reply(0); tick(); assert(radio.transmissions==5 && !pixel17_game_status().restore_pending); return 0;
            }
            if(scenario=="priority-stock-resume" || scenario=="priority-stock-reassert-rejected") {
                // Outlive Prepare's initial deadline while the actual Game lease stays healthy.
                for(unsigned i=0;i<3;++i) { clock_us+=2000000; assert(pixel17_game_heartbeat(42,serial)); tick(); }
                stock_end(stock_begin(0)); tick(); tick();
                assert(radio.transmissions==4 && !pixel17_game_status().restore_pending);
                const auto slot=stock_begin(0xf6); tick(); assert(radio.transmissions==4);
                stock_end(slot); tick(); tick(); sent(0xf3);
                assert(radio.transmissions==5 && pixel17_game_status().holding);
                reply(scenario=="priority-stock-reassert-rejected" ? 0x0c : 0); tick(); tick();
                if(scenario=="priority-stock-reassert-rejected") {
                    assert(!pixel17_game_status().holding && !pixel17_game_status().restore_pending && radio.transmissions==5);
                    return 0;
                }
                assert(pixel17_game_status().holding && pixel17_game_status().restore_pending && radio.transmissions==5);
                assert(pixel17_game_restore(42,serial)); tick(); sent(0xf6);
                reply(0); tick(); assert(radio.transmissions==6 && !pixel17_game_status().restore_pending); return 0;
            }
            if(scenario=="priority-reconnect") {
                const auto o=expected();
                packet_event({3,11,0,uint8_t(o.acl_handle),uint8_t(o.acl_handle>>8),
                    o.peer[5],o.peer[4],o.peer[3],o.peer[2],o.peer[1],o.peer[0],1,0});
                tick();
                const auto state=pixel17_game_status();
                assert(!state.holding && !state.restore_pending && radio.transmissions==4); return 0;
            }
            if(scenario=="priority-media-mask") {
                ++route.media_generation;
                assert(pixel17_game_restore(42,serial)); tick(); sent(0xf6); reply(0); tick();
                const auto s=pixel17_game_status();
                assert(!s.holding && !s.busy && packet_commands.size()<=1);
                assert(s.restore_pending==!packet_commands.empty()); return 0;
            }
            if(scenario=="priority-media-closed") refresh_available=false;
            if(scenario=="priority-expiry") { clock_us+=3000001; tick(); }
            else if(scenario=="priority-binder") { pixel17_game_cancel_owner(42); tick(); }
            else { assert(pixel17_game_restore(42,serial)); tick(); }
        }
        sent(0xf6);
        assert(!pixel17_game_status().holding && pixel17_game_status().restore_pending && radio.transmissions==5);
        if(scenario=="priority-late-restore") { clock_us+=1000001; tick(); }
        if(scenario=="priority-retry") {
            reply(0x0c); tick();
            assert(!pixel17_game_status().busy && pixel17_game_status().restore_pending);
            assert(pixel17_game_restore(42,serial)); tick(); sent(0xf6);
        }
        reply(0); tick();
        const auto state=pixel17_game_status();
        assert(!state.busy && !state.holding && !state.restore_pending);
        assert(radio.transmissions==(scenario=="priority-retry"?6U:5U)); return 0;
    }
    if(with_packets) {
        const auto tick=[&] { pixel17_game_runtime_monitor_for_test(); loop.run(); };
        const auto accepted=[&] { packet_event({0x0f,4,0,1,0x0f,4}); tick(); };
        const auto restored=[&] {
            if(keep_flush_baseline) assert(radio.transmissions==3 && radio.command[8]==0x27);
            else {
                assert(radio.command[8]==0x28 && radio.command[13]==0);
                radio.reply(write_event()); loop.run();
                assert(radio.command[8]==0x27);
                radio.reply(read_event(0)); loop.run();
            }
            const auto done=pixel17_game_status();
            assert(!done.holding && !done.busy && !done.restore_pending);
            assert(!done.packets.dirty && !done.packets.pending && done.current_slots==0);
        };
        const auto serial=submit(Pixel17GameOperation::Prepare); assert(serial); loop.run();
        radio.reply(read_event(0)); loop.run();
        radio.reply(write_event()); loop.run();
        if(scenario=="packets-unverified-profile") {
            assert(radio.command[8]==0x27);
            radio.reply(read_event(0)); loop.run();
            const auto held=pixel17_game_status();
            assert(held.holding && held.keep_flush_baseline && held.current_slots==held.baseline_slots);
            assert(held.packets.current==0xcc18 && packet_commands.empty());
            assert(pixel17_game_restore(42,serial)); tick();
            assert(!pixel17_game_status().restore_pending && radio.transmissions==3);
            return 0;
        }
        if(scenario=="packets-cancel-send") cancel_packet_send=true;
        radio.reply(read_event(target_slots(0))); loop.run();
        if(scenario=="packets-no-baseline") {
            assert(packet_commands.empty() && !pixel17_game_status().holding);
            restored(); return 0;
        }
        if(scenario!="packets-no-change" && scenario!="packets-stock-policy") {
            assert(packet_commands==std::vector<uint16_t>{0xee1c});
            assert(!pixel17_game_status().holding && pixel17_game_status().packets.pending);
            if(scenario=="packets-status-error") {
                packet_event({0x0f,4,0x0c,1,0x0f,4}); tick(); restored(); return 0;
            }
            accepted();
            assert(!pixel17_game_status().holding); // Command Status is not readback.
            if(scenario=="packets-timeout" || scenario=="packets-cancel-send") {
                if(scenario=="packets-timeout") clock_us+=1000001;
                tick();
                assert(!pixel17_game_status().holding && pixel17_game_status().restore_pending);
                assert(radio.transmissions==3 && packet_commands.size()==1);
                packet_changed(0xee1c); tick(); // Late event unlocks bounded same-owner restoration.
            } else if(scenario=="packets-mismatch") {
                packet_changed(0xcc18); tick(); restored(); return 0;
            } else {
                packet_changed(0xee1c); tick();
                assert(pixel17_game_status().holding && pixel17_game_status().packets.current==0xee1c);
            }
        } else {
            assert(packet_commands.empty() && pixel17_game_status().holding);
        }
        if(scenario=="packets-stock-policy") {
            const auto held=pixel17_game_status();
            assert(held.packets.known && held.packets.ready && held.packets.baseline==0xcc18 && held.packets.current==0xcc18);
            assert(!held.packets.pending && !held.packets.dirty && !held.restore_pending);
            assert(pixel17_game_clock_begin(42,serial,expected(),11,81)); loop.run();
            assert(clock_begins==1 && mock_clock.phase==EncoderClockPhase::Armed);
        }
        if(scenario.rfind("packets-foreign-",0)==0) {
            packet_event({3,11,0,0x35,2,7,5,4,3,2,1,1,0});
            packet_policy.command(0x235,0xcc18,false); tick();
            assert(pixel17_game_status().holding && pixel17_game_status().error==Pixel17HciStatus::Ok);
            const auto foreign_done=[&] { packet_event({0x1d,5,0,0x35,2,0x18,0xcc}); tick(); };
            if(scenario=="packets-foreign-settled") {
                accepted(); foreign_done();
                assert(pixel17_game_status().holding && pixel17_game_status().error==Pixel17HciStatus::Ok);
            } else {
                assert(pixel17_game_restore(42,serial)); loop.run();
                auto waiting=pixel17_game_status();
                assert(waiting.busy && !waiting.holding && waiting.restore_pending);
                assert(waiting.packets.dirty && !waiting.packets.pending && packet_commands.size()==1);
                if(scenario=="packets-foreign-timeout" || scenario=="packets-foreign-refresh-expiry") {
                    if(scenario=="packets-foreign-refresh-expiry") {
                        accepted();
                        during_refresh=[&] {
                            clock_us+=1000001;
                            packet_event({0x1d,5,0,0x35,2,0x18,0xcc});
                        };
                        tick(); during_refresh={};
                    } else { clock_us+=1000001; tick(); }
                    waiting=pixel17_game_status();
                    assert(!waiting.busy && waiting.restore_pending && waiting.error==Pixel17HciStatus::Timeout);
                    assert(packet_commands.size()==1);
                    accepted(); foreign_done(); // No automatic renewal after expiry.
                    assert(!pixel17_game_status().busy && pixel17_game_status().restore_pending);
                    assert(packet_commands.size()==1);
                    clock_us+=3000001; // The previous watchdog recovery window has also expired.
                    assert(!pixel17_game_restore(43,serial));
                    assert(pixel17_game_restore(42,serial));
                    tick(); // Watchdog may run before the queued explicit retry.
                } else if(scenario=="packets-foreign-rejected") {
                    packet_event({0x0f,4,0x0c,1,0x0f,4}); tick();
                } else if(scenario=="packets-foreign-disconnect") {
                    accepted(); packet_event({5,4,0,0x35,2,0x13}); tick();
                } else if(scenario=="packets-foreign-disconnect-before-status") {
                    packet_event({5,4,0,0x35,2,0x13}); tick();
                    assert(packet_commands.size()==1 && pixel17_game_status().busy);
                    accepted();
                } else {
                    if(scenario=="packets-foreign-owner") ++route.media_generation;
                    accepted(); foreign_done();
                    if(scenario=="packets-foreign-owner") {
                        assert(packet_commands.size()==1 && pixel17_game_status().restore_pending);
                        assert(!pixel17_game_status().busy && !pixel17_game_status().holding);
                        return 0;
                    }
                }
                assert(packet_commands.size()==2 && packet_commands.back()==0xcc18);
                foreign_done(); // Foreign readback cannot discharge our debt.
                assert(pixel17_game_status().packets.pending && pixel17_game_status().restore_pending);
                accepted(); packet_changed(0xcc18); tick(); restored();
                assert(packet_commands.size()==2);
                return 0;
            }
        }
        if(scenario=="packets-owner") {
            ++route.media_generation; tick();
            assert(!pixel17_game_status().holding && pixel17_game_status().restore_pending);
            assert(packet_commands.size()==1 && radio.transmissions==3);
            return 0;
        }
        if(scenario=="packets-clock-conflict") {
            packet_policy.command(route.acl_handle,0xcc18,false);
            assert(pixel17_game_clock_begin(42,serial,expected(),9,10)); loop.run();
            assert(clock_begins==0 && !pixel17_game_status().holding && pixel17_game_status().restore_pending);
            return 0;
        }
        if(scenario=="packets-expiry") { clock_us+=3000001; tick(); }
        else if(scenario!="packets-timeout" && scenario!="packets-cancel-send") { assert(pixel17_game_restore(42,serial)); loop.run(); }
        if(scenario!="packets-no-change" && scenario!="packets-stock-policy") {
            assert(packet_commands.size()==2 && packet_commands.back()==0xcc18);
            accepted(); assert(pixel17_game_status().restore_pending);
            if(scenario=="packets-late-restore") { clock_us+=1000001; tick(); }
            packet_changed(0xcc18); tick();
        }
        restored();
        if(scenario=="packets-stock-policy") assert(packet_commands.empty() && clock_cancels==1);
        return 0;
    }
    if(scenario.rfind("flush",0)==0) {
        const uint16_t original=scenario=="flush320" ? 320 : 0;
        const uint16_t target=target_slots(original);
        const auto serial=submit(Pixel17GameOperation::Prepare); assert(serial); loop.run();
        assert(!pixel17_game_status().baseline_known && radio.transmissions==1 && radio.command[8]==0x27);
        if(scenario=="flush-unknown") {
            radio.reply({0x0e,4,1,0x27,0x0c,0x0c}); loop.run();
            const auto failed=pixel17_game_status();
            assert(!failed.baseline_known && !failed.holding && !failed.restore_pending && !failed.busy);
            assert(failed.phase==Pixel17GamePhase::Failed && radio.transmissions==1); return 0;
        }
        if(scenario=="flush-cancel-before-read") pixel17_game_cancel_owner(42);
        radio.reply(read_event(original)); loop.run();
        if(scenario=="flush-cancel-before-read") {
            const auto cancelled=pixel17_game_status();
            assert(!cancelled.holding && !cancelled.busy && !cancelled.restore_pending && radio.transmissions==1);
            return 0;
        }
        assert(radio.transmissions==2 && radio.command[8]==0x28);
        assert(radio.command[13]==uint8_t(target) && radio.command[14]==uint8_t(target>>8));
        radio.reply(write_event()); loop.run();
        assert(radio.transmissions==3 && radio.command[8]==0x27);
        if(scenario=="flush-stale") ++route.media_generation;
        radio.reply(read_event(scenario=="flush-misread" ? target+1 : target)); loop.run();
        if(scenario=="flush-stale") {
            pixel17_game_runtime_tick_for_test(); loop.run();
            const auto failed=pixel17_game_status();
            assert(!failed.holding && !failed.busy && failed.restore_pending && radio.transmissions==3);
            assert(failed.phase==Pixel17GamePhase::Quarantined); return 0;
        }
        if(scenario!="flush-misread") {
            const auto held=pixel17_game_status();
            assert(held.holding && !held.busy && held.baseline_known && held.current_known);
            assert(held.baseline_slots==original && held.current_slots==target);
            assert(held.restore_pending==(original!=target));
            assert(!pixel17_game_heartbeat(43,serial) && !pixel17_game_restore(42,serial+1));
            assert(pixel17_game_status().holding);
            if(scenario=="flush-expiry") {
                clock_us+=3000001; pixel17_game_runtime_monitor_for_test();
            } else assert(pixel17_game_restore(42,serial));
            pixel17_game_runtime_tick_for_test(); loop.run();
        }
        if(pixel17_game_status().restore_pending) {
            assert(radio.command[8]==0x28 && radio.command[13]==uint8_t(original) && radio.command[14]==uint8_t(original>>8));
            radio.reply(write_event()); loop.run(); radio.reply(read_event(original)); loop.run();
        }
        const auto restored=pixel17_game_status();
        assert(!restored.holding && !restored.busy && !restored.restore_pending);
        assert(restored.current_known && restored.current_slots==original && restored.baseline_slots==original);
        assert(restored.phase==((scenario=="flush-misread" || scenario=="flush-expiry") ? Pixel17GamePhase::Failed : Pixel17GamePhase::Complete));
        assert(radio.transmissions==((original!=target || scenario=="flush-misread") ? 5U : 3U));
        return 0;
    }
    if(scenario=="watchdog-start") {
        assert(submit(Pixel17GameOperation::Roundtrip));
        clock_us+=6000000; pixel17_game_runtime_monitor_for_test();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending && status.phase==Pixel17GamePhase::Failed);
        assert(status.error==Pixel17HciStatus::Timeout && !radio.transmissions);
        loop.run(); assert(!radio.transmissions); return 0;
    }
    if(scenario=="expired-dispatch") {
        assert(submit(Pixel17GameOperation::Roundtrip));
        clock_us+=5000001; loop.run();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending && status.phase==Pixel17GamePhase::Failed);
        assert(!radio.transmissions); return 0;
    }
    if(scenario=="read") {
        assert(submit(Pixel17GameOperation::Read)); loop.run(); radio.reply(read_event(0)); loop.run();
        const auto status=pixel17_game_status();
        assert(status.phase==Pixel17GamePhase::Complete && !status.busy && !status.restore_pending);
        assert(status.baseline_known && status.baseline_slots==0 && radio.transmissions==1); return 0;
    }
    if(scenario=="allocation") {
        radio.allocation_fails=true;
        assert(submit(Pixel17GameOperation::Roundtrip)); loop.run();
        const auto status=pixel17_game_status();
        assert(status.phase==Pixel17GamePhase::Failed && !status.busy && !status.restore_pending);
        assert(!radio.transmissions); return 0;
    }
    if(scenario.rfind("hold",0)==0 || scenario.rfind("clock",0)==0) {
        const uint16_t original=scenario=="hold320" ? 320 : scenario.rfind("hold96",0)==0 ? 96 : 0;
        const auto held=submit(Pixel17GameOperation::Prepare); assert(held); loop.run();
        radio.reply(read_event(original)); loop.run(); radio.reply(write_event()); loop.run();
        const auto target=target_slots(original);
        radio.reply(read_event(target)); loop.run();
        auto status=pixel17_game_status();
        assert(status.holding && !status.busy && status.restore_pending==(original!=target) && status.phase==Pixel17GamePhase::Holding);
        assert(status.baseline_slots==original && status.current_slots==target && radio.transmissions==3);
        if(scenario=="hold96" || scenario=="hold96-expiry") {
            assert(pixel17_game_heartbeat(42,held));
            if(scenario=="hold96") assert(pixel17_game_restore(42,held));
            else { clock_us+=3000001; pixel17_game_runtime_monitor_for_test(); }
            loop.run(); status=pixel17_game_status();
            assert(!status.holding && !status.busy && !status.restore_pending);
            assert(status.baseline_slots==96 && status.current_slots==96 && radio.transmissions==3);
            assert(status.phase==(scenario=="hold96" ? Pixel17GamePhase::Complete : Pixel17GamePhase::Failed));
            return 0;
        }
        const auto finish_restore=[&](Pixel17HciStatus error,bool quarantined=false) {
            pixel17_game_runtime_tick_for_test(); loop.run();
            if(keep_flush_baseline) {
                const auto done=pixel17_game_status();
                assert(!done.holding && !done.busy && !done.restore_pending && done.error==error);
                assert(done.current_known && done.current_slots==original && radio.transmissions==3);
                assert(done.phase==(error==Pixel17HciStatus::Ok?Pixel17GamePhase::Complete:Pixel17GamePhase::Failed));
                return;
            }
            if(quarantined) {
                const auto failed=pixel17_game_status();
                assert(!failed.holding && !failed.busy && failed.restore_pending && failed.phase==Pixel17GamePhase::Quarantined);
                assert(radio.transmissions==3); return;
            }
            assert(radio.command[8]==0x28 && radio.command[13]==uint8_t(original));
            assert(radio.command[14]==uint8_t(original>>8));
            radio.reply(write_event()); loop.run(); radio.reply(read_event(original)); loop.run();
            const auto restored=pixel17_game_status();
            assert(!restored.holding && !restored.busy && !restored.restore_pending && restored.error==error);
        };
        if(scenario=="hold-graceful-refresh") {
            bool restored=false;
            during_refresh=[&] {
                if(!restored) { restored=true; assert(pixel17_game_restore(42,held)); }
            };
            pixel17_game_runtime_tick_for_test(); loop.run(); during_refresh={};
            assert(restored && pixel17_game_status().error==Pixel17HciStatus::Ok);
            finish_restore(Pixel17HciStatus::Ok);
            assert(pixel17_game_status().phase==Pixel17GamePhase::Complete); return 0;
        }
        if(scenario=="hold0" || scenario=="hold320") {
            const auto deadline=status.lease_deadline_ns;
            assert(!pixel17_game_heartbeat(43,held) && !pixel17_game_heartbeat(42,held+1));
            assert(!pixel17_game_restore(43,held) && !pixel17_game_restore(42,held+1));
            assert(pixel17_game_status().lease_deadline_ns==deadline);
            clock_us+=2500000; assert(pixel17_game_heartbeat(42,held));
            clock_us+=2500000; assert(pixel17_game_heartbeat(42,held));
            pixel17_game_runtime_tick_for_test(); loop.run(); assert(pixel17_game_status().holding);
            // The initial preparation deadline is now past; the renewed HOLD lease owns admission.
            clock_us+=100000; assert(pixel17_game_restore(42,held));
            finish_restore(Pixel17HciStatus::Ok);
            assert(pixel17_game_status().phase==Pixel17GamePhase::Complete); return 0;
        }
        if(scenario=="hold-expiry") {
            clock_us+=3000001; pixel17_game_runtime_monitor_for_test(); loop.run();
            assert(!pixel17_game_heartbeat(42,held));
            finish_restore(Pixel17HciStatus::Timeout); return 0;
        }
        if(scenario=="hold-binder") {
            pixel17_game_cancel_owner(43); assert(pixel17_game_status().holding);
            pixel17_game_cancel_owner(42); finish_restore(Pixel17HciStatus::Cancelled); return 0;
        }
        if(scenario=="hold-stalled") {
            pixel17_game_runtime_tick_for_test(); clock_us+=1100000;
            assert(!pixel17_game_heartbeat(42,held));
            assert(!pixel17_game_status().holding);
            loop.run(); finish_restore(Pixel17HciStatus::DispatchFailed); return 0;
        }
        if(scenario=="hold-query-no-renew") {
            const auto deadline=status.lease_deadline_ns;
            clock_us+=2000000; assert(pixel17_game_refresh()); loop.run();
            assert(pixel17_game_status().lease_deadline_ns==deadline);
            clock_us+=1000001; pixel17_game_runtime_monitor_for_test(); loop.run();
            finish_restore(Pixel17HciStatus::Timeout); return 0;
        }
        auto wrong=expected(); ++wrong.encoder_generation;
        assert(!pixel17_game_clock_begin(43,held,expected(),9,100));
        assert(!pixel17_game_clock_begin(42,held+1,expected(),9,100));
        assert(!pixel17_game_clock_begin(42,held,wrong,9,100));
        assert(!pixel17_game_clock_begin(42,held,expected(),10,100));
        assert(!pixel17_game_clock_begin(42,held,expected(),9,501));
        assert(!pixel17_game_clock_begin(42,held,expected(),9,100,true));
        assert(!pixel17_game_clock_begin(42,held,expected(),11,112,true));
        if(scenario.rfind("clock-retry",0)==0) clock_rejection=EncoderClockRejection::DueDebt;
        if(scenario=="clock-static-refusal") clock_rejection=EncoderClockRejection::Priming;
        const bool paced=scenario=="clock-retry-success";
        const auto request=pixel17_game_clock_begin(42,held,expected(),paced?11:9,100,paced);
        assert(request && pixel17_game_status().clock_pending && !clock_begins);
        if(scenario.rfind("clock-retry",0)==0 || scenario=="clock-static-refusal") {
            loop.run(); assert(!clock_begins && clock_attempts==1 && paced_attempts==size_t(paced));
            if(scenario=="clock-static-refusal") {
                assert(!pixel17_game_status().clock_pending);
                pixel17_game_clock_opportunity(); loop.run(); assert(clock_attempts==1);
            } else {
                assert(pixel17_game_status().clock_pending && !pixel17_game_status().clock.serial);
                pixel17_game_runtime_monitor_for_test(); loop.run(); assert(clock_attempts==1); // Polling is not progress.
                if(scenario=="clock-retry-expiry") {
                    clock_us+=1100000; pixel17_game_runtime_monitor_for_test(); loop.run();
                    assert(!pixel17_game_status().clock_pending);
                    pixel17_game_clock_opportunity(); loop.run(); assert(clock_attempts==1);
                } else if(scenario=="clock-retry-owner") {
                    ++route.encoder_generation;
                    pixel17_game_clock_opportunity(); loop.run();
                    assert(!clock_begins && clock_attempts==1 && !pixel17_game_status().clock_pending);
                } else {
                    for(unsigned i=0;i<20;++i) pixel17_game_clock_opportunity();
                    assert(loop.tasks.size()==1);
                    if(scenario=="clock-retry-cancel") assert(pixel17_game_clock_cancel(42,held));
                    else if(scenario=="clock-retry-success") clock_rejection=EncoderClockRejection::None;
                    loop.run();
                    if(scenario=="clock-retry-success") {
                        assert(clock_begins==1 && clock_attempts==2 && paced_attempts==2 && !pixel17_game_status().clock_pending);
                        assert(pixel17_game_status().clock_request_serial==request && pixel17_game_status().clock.serial);
                        pixel17_game_clock_cancel(42,held);
                    } else if(scenario=="clock-retry-cancel") assert(!clock_begins && clock_attempts==1);
                    else {
                        assert(!clock_begins && clock_attempts==2 && pixel17_game_status().clock_pending);
                        pixel17_game_clock_cancel(42,held);
                    }
                }
            }
            assert(pixel17_game_restore(42,held)); finish_restore(Pixel17HciStatus::Ok); return 0;
        }
        if(scenario=="hold96-restore-inflight") {
            during_clock_begin=[&] {
                assert(pixel17_game_restore(42,held));
                const auto pending=pixel17_game_status();
                assert(!pending.holding && !pending.restore_pending && pending.clock_pending);
                assert(!submit(Pixel17GameOperation::Read));
            };
            loop.run(); during_clock_begin={};
            status=pixel17_game_status();
            assert(!status.holding && !status.restore_pending && !status.clock_pending && status.clock.effective_interval_tenths==10);
            assert(status.phase==Pixel17GamePhase::Complete && status.error==Pixel17HciStatus::Ok);
            assert(radio.transmissions==3 && clock_cancels==1); return 0;
        }
        if(scenario=="clock-cancel-pending") {
            assert(!pixel17_game_clock_cancel(43,held) && pixel17_game_status().clock_pending);
            assert(pixel17_game_clock_cancel(42,held)); loop.run();
            assert(!clock_begins && !pixel17_game_status().clock_pending);
            assert(pixel17_game_restore(42,held)); finish_restore(Pixel17HciStatus::Ok); return 0;
        }
        if(scenario=="clock-invalidated-begin") {
            during_clock_begin=[&] {
                const auto previous=route; route.streaming=false;
                pixel17_game_invalidated(Pixel17GameInvalidation::Stop,previous);
            };
            loop.run(); during_clock_begin={};
            assert(clock_begins==1 && clock_cancels==1 && mock_clock.effective_interval_tenths==10);
            finish_restore(Pixel17HciStatus::StaleOwner); return 0;
        }
        if(scenario=="clock-cancel-inflight") {
            during_clock_begin=[&] {
                assert(pixel17_game_clock_cancel(42,held));
                // A mic may not trust nominal10 until this begin returns and its
                // newly allocated encoder serial has actually been cancelled.
                assert(pixel17_game_status().clock_pending);
            };
            loop.run(); during_clock_begin={};
            assert(clock_begins==1 && clock_cancels==1 && !pixel17_game_status().clock_pending);
            assert(mock_clock.effective_interval_tenths==10);
            assert(pixel17_game_restore(42,held)); finish_restore(Pixel17HciStatus::Ok); return 0;
        }
        loop.run(); status=pixel17_game_status();
        assert(!status.clock_pending && status.clock_request_serial==request && status.clock.serial==mock_clock.serial);
        assert(status.clock.encoder_generation==route.encoder_generation && clock_begins==1);
        mock_clock.phase=EncoderClockPhase::Active; mock_clock.effective_interval_tenths=9;
        if(scenario=="clock-wrong-thread") {
            radio.is_main=false; pixel17_game_runtime_tick_for_test(); loop.run(); radio.is_main=true;
            assert(!pixel17_game_status().holding && mock_clock.effective_interval_tenths==10 && clock_cancels==1);
            finish_restore(Pixel17HciStatus::DispatchFailed); return 0;
        }
        if(scenario=="clock-stop" || scenario=="clock-sco" || scenario=="clock-wrong-channel") {
            const auto previous=route; ++route.encoder_generation; route.encoder_ready=false; route.route_valid=false;
            if(scenario=="clock-stop") route.streaming=false;
            if(scenario=="clock-wrong-channel") ++route.media_cid;
            if(scenario=="clock-sco") route.native_sco=true;
            const auto before_refreshes=refreshes;
            auto unrelated=previous; ++unrelated.media_generation;
            pixel17_game_invalidated(Pixel17GameInvalidation::Stop,unrelated);
            assert(pixel17_game_status().holding); // A different old owner cannot cancel this hold.
            pixel17_game_invalidated(scenario=="clock-sco" ? Pixel17GameInvalidation::Sco : Pixel17GameInvalidation::Stop,previous);
            const auto invalidated=pixel17_game_status(); // The app can read here before any queued refresh.
            assert(!invalidated.holding && invalidated.serial==held && invalidated.error==Pixel17HciStatus::StaleOwner);
            assert(invalidated.host.streaming==route.streaming && invalidated.host.native_sco==route.native_sco);
            assert(invalidated.host.encoder_generation==route.encoder_generation &&
                invalidated.host.media_cid==route.media_cid && !invalidated.host.route_valid);
            assert(invalidated.owner.encoder_generation==previous.encoder_generation);
            assert(refreshes==before_refreshes); // Publishing the already-owned snapshot must not scan memory again.
            assert(mock_clock.effective_interval_tenths==10 && clock_cancels==1); // Before dispatching main.
            finish_restore(Pixel17HciStatus::StaleOwner,scenario=="clock-wrong-channel"); return 0;
        }
        if(scenario=="clock-expiry") {
            clock_us+=3000001; pixel17_game_runtime_monitor_for_test();
            assert(mock_clock.effective_interval_tenths==10 && clock_cancels==1);
            loop.run(); finish_restore(Pixel17HciStatus::Timeout); return 0;
        }
        if(scenario=="clock-new-token") {
            mock_clock.phase=EncoderClockPhase::Completed; mock_clock.effective_interval_tenths=10;
            pixel17_game_runtime_monitor_for_test(); loop.run();
            const auto next=pixel17_game_clock_begin(42,held,expected(),11,50); assert(next && next!=request);
            pixel17_game_runtime_monitor_for_test();
            assert(pixel17_game_status().clock_pending && !pixel17_game_status().clock.serial);
            loop.run(); assert(pixel17_game_status().clock.serial!=status.clock.serial);
        }
        assert(!pixel17_game_clock_cancel(43,held));
        assert(pixel17_game_clock_cancel(42,held) && mock_clock.effective_interval_tenths==10);
        assert(pixel17_game_restore(42,held)); finish_restore(Pixel17HciStatus::Ok); return 0;
    }
    const uint16_t baseline=scenario=="baseline320" ? 320 : 0;
    assert(submit(Pixel17GameOperation::Roundtrip));
    assert(!submit(Pixel17GameOperation::Roundtrip)); loop.run();
    if(scenario=="cancel-at-write") {
        // This refresh is the selected target admission, after the baseline READ
        // completes. It must not inherit the relaxed restoration-only gate.
        const auto invalidate_at=refreshes+2;
        during_refresh=[&] {
            if(refreshes==invalidate_at) {
                const auto previous=route; ++route.encoder_generation;
                route.encoder_ready=false; route.route_valid=false; route.native_sco=true;
                pixel17_game_invalidated(Pixel17GameInvalidation::EncoderChanged,previous);
            }
        };
        radio.reply(read_event(baseline)); loop.run(); during_refresh={};
        assert(radio.transmissions==1); // No target command was submitted.
        pixel17_game_runtime_tick_for_test(); loop.run();
        assert(radio.transmissions==2 && radio.command[8]==0x28 && radio.command[13]==baseline);
        radio.reply(write_event()); loop.run(); radio.reply(read_event(baseline)); loop.run();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending && status.phase==Pixel17GamePhase::Failed); return 0;
    }
    radio.reply(read_event(baseline)); loop.run();
    assert(radio.command[8]==0x28 && radio.command[13]==uint8_t(target_slots(baseline)) &&
        radio.command[14]==uint8_t(target_slots(baseline)>>8) && radio.transmissions==2);
    if(scenario=="late-target") {
        clock_us+=1100000; pixel17_game_runtime_tick_for_test(); loop.run();
        assert(pixel17_game_status().restore_pending);
        pixel17_game_runtime_monitor_for_test();
        clock_us+=2100000; pixel17_game_runtime_monitor_for_test();
        assert(!pixel17_game_status().busy && pixel17_game_status().restore_pending);
        loop.run();
        radio.reply(write_event()); loop.run();
        assert(pixel17_game_status().busy);
        pixel17_game_runtime_tick_for_test(); loop.run();
        assert(radio.command[8]==0x28 && radio.command[13]==baseline && radio.transmissions==3);
        radio.reply(write_event()); loop.run(); radio.reply(read_event(baseline)); loop.run();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending && status.error==Pixel17HciStatus::Timeout); return 0;
    }
    if(scenario=="expired-tick") {
        pixel17_game_runtime_tick_for_test(); clock_us+=2000000; loop.run();
        assert(pixel17_game_status().restore_pending);
        radio.reply(write_event()); loop.run();
        assert(radio.command[8]==0x28 && radio.command[13]==baseline && radio.transmissions==3);
        radio.reply(write_event()); loop.run(); radio.reply(read_event(baseline)); loop.run();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending && status.phase==Pixel17GamePhase::Failed); return 0;
    }
    if(scenario=="pause-restore" || scenario=="wrong-cid" || scenario=="new-media") {
        const auto previous=route; ++route.encoder_generation;
        route.encoder_ready=false; route.route_valid=false; route.native_sco=true;
        if(scenario=="wrong-cid") ++route.media_cid;
        if(scenario=="new-media") ++route.media_generation;
        pixel17_game_invalidated(Pixel17GameInvalidation::Stop,previous);
        const auto invalidated=pixel17_game_status();
        assert(invalidated.host.media_generation==route.media_generation && invalidated.host.media_cid==route.media_cid);
        assert(invalidated.owner.media_generation==previous.media_generation); // Cleanup never adopts the replacement route.
        pixel17_game_runtime_tick_for_test(); loop.run();
        // Targetwrite still belongs to native. Cancel doesn't free its context.
        assert(radio.transmissions==2);
        radio.reply(write_event()); loop.run();
        pixel17_game_runtime_tick_for_test(); loop.run();
        if(scenario!="pause-restore") {
            const auto status=pixel17_game_status();
            assert(status.restore_pending && !status.busy && status.phase==Pixel17GamePhase::Quarantined);
            assert(radio.transmissions==2);
            pixel17_game_runtime_tick_for_test(); loop.run(); assert(radio.transmissions==2);
            assert(!submit(Pixel17GameOperation::Read)); return 0;
        }
        assert(radio.transmissions==3 && radio.command[8]==0x28 && radio.command[13]==baseline);
        radio.reply(write_event()); loop.run(); radio.reply(read_event(baseline)); loop.run();
        const auto status=pixel17_game_status();
        assert(!status.restore_pending && !status.busy && status.phase==Pixel17GamePhase::Failed); return 0;
    }
    radio.reply(write_event()); loop.run();
    assert(radio.command[8]==0x27 && radio.transmissions==3);
    if(scenario=="restore-allocation") radio.allocation_fails=true;
    const bool dirty_readback=keep_flush_baseline && (scenario=="restore-allocation" || scenario=="late-restore");
    // Even an unchanged target needs cleanup if controller readback disagrees with its captured baseline.
    radio.reply(read_event(uint16_t(target_slots(baseline)+(dirty_readback?1:0)))); loop.run();
    if(keep_flush_baseline && !dirty_readback) {
        const auto done=pixel17_game_status();
        assert(!done.busy && !done.holding && !done.restore_pending && done.phase==Pixel17GamePhase::Complete);
        assert(done.baseline_known && done.current_known && done.baseline_slots==baseline && done.current_slots==baseline);
        assert(radio.transmissions==3); // Matching readback removes an unnecessary restoration allocation.
        return 0;
    }
    if(scenario=="restore-allocation") {
        const auto status=pixel17_game_status();
        assert(!status.busy && status.restore_pending && status.phase==Pixel17GamePhase::Quarantined);
        assert(radio.transmissions==3);
        pixel17_game_runtime_tick_for_test(); loop.run(); assert(radio.transmissions==3);
        assert(!submit(Pixel17GameOperation::Read)); return 0;
    }
    assert(radio.command[8]==0x28 && radio.command[13]==uint8_t(baseline) && radio.command[14]==uint8_t(baseline>>8));
    if(scenario=="late-restore") {
        const auto before=radio.transmissions;
        clock_us+=1100000; pixel17_game_runtime_tick_for_test(); loop.run();
        pixel17_game_runtime_monitor_for_test(); clock_us+=2100000;
        pixel17_game_runtime_monitor_for_test();
        assert(!pixel17_game_status().busy && pixel17_game_status().restore_pending); loop.run();
        radio.reply(write_event()); loop.run();
        pixel17_game_runtime_tick_for_test(); loop.run();
        // A late cleanup ACK schedules READ verification, never another WRITE.
        assert(radio.transmissions==before+1 && radio.command[8]==0x27);
        radio.reply(read_event(baseline)); loop.run();
        const auto status=pixel17_game_status();
        assert(!status.busy && !status.restore_pending &&
            status.error==(dirty_readback?Pixel17HciStatus::Malformed:Pixel17HciStatus::Timeout)); return 0;
    }
    radio.reply(write_event()); loop.run();
    assert(radio.command[8]==0x27 && radio.transmissions==5);
    radio.reply(read_event(baseline)); loop.run();
    const auto status=pixel17_game_status();
    assert(status.phase==Pixel17GamePhase::Complete && !status.busy && !status.restore_pending);
    assert(status.baseline_known && status.current_known && status.baseline_slots==baseline && status.current_slots==baseline);
}
