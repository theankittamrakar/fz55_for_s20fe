#pragma once
#include <algorithm>
#include <cstdint>
#include <functional>
#include <thread>
#include <vector>

namespace fz {

inline void parallelRows(int rows, const std::function<void(int, int)>& work) {
    const int n = std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    for (int t = 0; t < n; t++)
        pool.emplace_back(work, int(int64_t(rows) * t / n), int(int64_t(rows) * (t + 1) / n));
    for (auto& t : pool) t.join();
}

}  // namespace fz
