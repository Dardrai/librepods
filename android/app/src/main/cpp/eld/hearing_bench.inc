// SPDX-License-Identifier: GPL-3.0-or-later
// Private Android lab build, included inside encoder_interface.cpp. Access to
// current and its producer is serialized by the existing encoder mutex.
// A fresh encoder runs only between verified quiet boundaries of a bench check.
struct HearingTrial {
    struct Frame {
        int32_t pcm[960];
        uint8_t au[321];
        size_t bytes;
    };
    static constexpr unsigned Slots = 16;
    static constexpr int32_t Ceiling = 2147484; // reject unrelated signals above -60 dBFS
    static constexpr int Rate = 256000;
    Frame fifo[Slots]{};
    std::atomic<unsigned> next{0}, consumed{0};
    std::atomic<int> end{0};
    uint64_t owner = 0, deadline = 0;
    int trial = 0;
    HearingObserver* meter = nullptr;
    EldFdkEncoder* precision = nullptr;
    static inline HearingTrial* current = nullptr;
    static inline unsigned quiet = 0;

    ~HearingTrial() {
        ho_destroy(meter);
        eld_fdk_close(&precision);
    }

    static int stop(int reason) {
        auto* t = current;
        if (!t) return 0;
        current = nullptr;
        const int count = int(t->next.load());
        t->end.store(reason);
        return count;
    }

    static void invalidate() {
        quiet = 0;
        stop(-1);
    }

    static bool silent(const int32_t* pcm) {
        // The mixer can dither digital zero. Keep the bound below the test signals.
        return std::all_of(pcm,pcm+960,[](int32_t v){return v>=-256 && v<=256;});
    }

    static EldFdkEncoder* select(const int32_t* pcm, bool eligible) {
        if (!eligible) {
            invalidate();
        } else {
            quiet = silent(pcm) ? std::min(quiet+1, 50u) : 0;
            if (current && (real_us() >= current->deadline ||
                std::any_of(pcm,pcm+960,[](int32_t v){return v < -Ceiling || v > Ceiling;})))
                stop(-2);
        }
        return current && current->precision ? current->precision : state.encoder;
    }

    static void accepted(const AccessUnit& au, bool sent) {
        auto* t = current;
        if (!t) return;
        const unsigned n = t->next.load();
        if (!sent || !au.size || au.size>321 || n>=350 || n-t->consumed.load()>=Slots) {
            stop(-3);
            return;
        }
        Frame& f = t->fifo[n%Slots];
        std::memcpy(f.pcm,state.pcm_q31.data(),sizeof(f.pcm));
        std::memcpy(f.au,au.data.data(),au.size);
        f.bytes = au.size;
        t->next.store(n+1);
    }

    static void* observe(void* context) {
        std::unique_ptr<HearingTrial> t(static_cast<HearingTrial*>(context));
        unsigned read=0;
        bool valid=true;
        for (;;) {
            const int end=t->end.load();
            if(end<0) break;
            if(read<t->next.load()) {
                auto& f=t->fifo[read%Slots];
                valid = valid && ho_push(t->meter,f.pcm,f.au,f.bytes);
                f=Frame{};
                t->consumed.store(++read);
            } else if(end>0) break;
            else {
                if (std::chrono::steady_clock::now() >= t->expiry) {
                    std::lock_guard<std::mutex> hold(mutex);
                    if (current==t.get()) stop(-4);
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(4));
            }
        }
        // The producer has dropped its reference under mutex. No PCM or AUs
        // ever leave this short in-memory FIFO. Only numeric summaries are logged.
        // __android_log_print truncates formatted messages at 1023 bytes on
        // the Pixel. Write a single bounded record, below logd's entry limit.
        char report[3900] = "run=0 ";
        report[4] = char('0' + t->trial);
        if(valid && t->end.load()>0 && ho_finish(t->meter,report+6,sizeof(report)-6))
            __android_log_write(ANDROID_LOG_INFO,"LibrePodsMeter",report);
        else __android_log_print(ANDROID_LOG_INFO,"LibrePodsMeter","run=%d invalid=%d",t->trial,
                                 t->end.load()>0 ? -9 : t->end.load());
        return nullptr;
    }
    std::chrono::steady_clock::time_point expiry;

    static int request(uint64_t owner, const uint8_t* peer, int trial) {
        if (!owner || trial<0 || trial>6) return -1;
        if (!trial) {
            std::lock_guard<std::mutex> hold(mutex);
            if (!current || owner!=current->owner) return 0;
            const bool clean=quiet>=4;
            int frames=stop(clean?1:-5);
            return clean?frames:-5;
        }
        if(!peer) return -1;
        auto t=std::unique_ptr<HearingTrial>(new(std::nothrow) HearingTrial);
        if(!t) return -2;
        t->owner=owner;
        t->trial=trial;
        const bool right = trial>=5;
        t->meter=ho_create(right?6000:2000, right?1:0, trial<=2?-66.0:right?-109.75:-104.668527);
        if(!t->meter || !ho_set_onset(t->meter,9600)) return -2;
        if(trial%2==0) {
            auto api=eld_owned_hearing_fdk_api();
            EldFdkConfig cfg{};
            if(eld_fdk_open(&api,Rate,&t->precision,&cfg)!=ELD_FDK_OK ||
               cfg.frame_samples!=480 || cfg.sample_rate!=48000 || cfg.channels!=2 ||
               cfg.pcm_sample_bytes!=4 || cfg.max_au_bytes!=321) return -3;
        }
        std::lock_guard<std::mutex> hold(mutex);
        const auto now=real_us(), last=state.status.continuity.last_media_us;
        if (current || !state.encoder || !state.status.active || state.status.failed ||
            state.filled || !last || now<last || now-last>50000 || clock_pending() ||
            state.status.continuity.underflow_run ||
            state.config.pcm_sample_bytes!=4 || state.status.bitrate!=Rate ||
            state.primer || state.staged.size || !real_us()) return -4;
        if(std::memcmp(state.status.peer,peer,6)!=0) return -6;
        if(quiet<6) return -7;
        t->deadline=real_us()+3500000;
        t->expiry=std::chrono::steady_clock::now()+std::chrono::seconds(4);
        pthread_t thread;
        if(pthread_create(&thread,nullptr,observe,t.get())) return -8;
        quiet=0;
        current=t.release();
        pthread_detach(thread);
        return 1;
    }
};
