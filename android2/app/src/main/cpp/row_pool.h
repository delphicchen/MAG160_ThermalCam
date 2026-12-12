// A fixed set of worker threads that run the row bands of one image job at a time: the
// display frame interpolation's warp (frame_interp.cpp) and, on the desktop, the SR range
// guard + palette (sr_core.h, desktop/native/sr). Shared by the phone and the desktop app.
#pragma once

#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

/**
 * Fixed worker threads for row bands: starting and joining three std::threads
 * per frame cost more than some of the bands they ran. [run] hands part 0 to the caller
 * and parts 1.. to the workers, and returns when all are done. One caller at a time.
 */
class RowPool {
public:
    explicit RowPool(int workers) {
        for (int i = 0; i < workers; i++) std::thread([this] { loop(); }).detach();
    }

    void run(int parts, const std::function<void(int)>& fn) {
        if (parts <= 1) { fn(0); return; }
        {
            std::lock_guard<std::mutex> lk(m_);
            job_ = &fn; parts_ = parts; next_ = 1; pending_ = parts - 1; ++gen_;
        }
        wake_.notify_all();
        fn(0);
        std::unique_lock<std::mutex> lk(m_);
        done_.wait(lk, [this] { return pending_ == 0; });
        job_ = nullptr;
    }

private:
    void loop() {
        unsigned seen = 0;
        std::unique_lock<std::mutex> lk(m_);
        for (;;) {
            wake_.wait(lk, [&] { return gen_ != seen; });
            seen = gen_;
            while (next_ < parts_) {
                const int part = next_++;
                const std::function<void(int)>* fn = job_;
                lk.unlock();
                (*fn)(part);
                lk.lock();
                if (--pending_ == 0) done_.notify_one();
            }
        }
    }

    std::mutex m_;
    std::condition_variable wake_, done_;
    const std::function<void(int)>* job_ = nullptr;
    int parts_ = 0, next_ = 0, pending_ = 0;
    unsigned gen_ = 0;
};
