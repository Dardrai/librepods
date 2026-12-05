// SPDX-License-Identifier: GPL-3.0-or-later
// In-memory stand-in for the four Bionic property operations used by the sender.
#pragma once
#include <cstdint>
#include <map>
#include <string>

#define PROP_VALUE_MAX 92
struct prop_info {
    std::string value;
    uint32_t serial;
};
inline std::map<std::string, prop_info> test_properties;
inline uint32_t test_property_serial = 1;
inline unsigned test_property_lookups = 0;
inline void test_set_property(const char* name, const std::string& value) {
    test_properties[name] = {value, ++test_property_serial};
}
inline uint32_t __system_property_area_serial() { return test_property_serial; }
inline const prop_info* __system_property_find(const char* name) {
    ++test_property_lookups;
    auto it = test_properties.find(name);
    return it == test_properties.end() ? nullptr : &it->second;
}
inline uint32_t __system_property_serial(const prop_info* prop) { return prop->serial; }
inline void __system_property_read_callback(const prop_info* prop,
        void (*read)(void*, const char*, const char*, uint32_t), void* context) {
    read(context, nullptr, prop->value.c_str(), prop->serial);
}
