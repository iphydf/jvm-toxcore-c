#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <utility>
#include <vector>

/**
 * Events since the last `take`. Each event is a tag byte followed by its
 * fields, in native byte order. `ToxCoreEventReader` and `ToxAvEventReader`
 * read them on the Kotlin side.
 *
 * This is locked, because callbacks can come from two threads. ToxAV calls the
 * call state callbacks from `tox_iterate` and the frame callbacks from
 * `toxav_iterate`.
 */
class EventWriter
{
public:
  /** An event being written. This keeps the writer locked. */
  class Event
  {
  public:
    Event (EventWriter &writer, uint8_t tag)
      : lock (writer.mutex)
      , buffer (writer.buffer)
    {
      buffer.push_back (tag);
    }

    void b (bool value) { buffer.push_back (value); }
    void i32 (int64_t value) { put (static_cast<int32_t> (value)); }
    void i64 (int64_t value) { put (value); }

    void
    bytes (uint8_t const *data, size_t length)
    {
      i32 (length);
      put (data, length);
    }

    void
    string (char const *value)
    {
      bytes (reinterpret_cast<uint8_t const *> (value), std::strlen (value));
    }

    void
    shorts (int16_t const *data, size_t count)
    {
      i32 (count);
      put (data, count * sizeof *data);
    }

  private:
    template<typename T>
    void put (T value) { put (&value, sizeof value); }

    void
    put (void const *data, size_t size)
    {
      if (size == 0)
        return;
      auto const *bytes = static_cast<uint8_t const *> (data);
      buffer.insert (buffer.end (), bytes, bytes + size);
    }

    std::lock_guard<std::mutex> lock;
    std::vector<uint8_t> &buffer;
  };

  Event event (uint8_t tag) { return Event (*this, tag); }

  /** Take the events written since the last `take`. */
  std::vector<uint8_t>
  take ()
  {
    std::lock_guard<std::mutex> lock (mutex);
    return std::exchange (buffer, {});
  }

private:
  std::mutex mutex;
  std::vector<uint8_t> buffer;
};

/**
 * Functions for the frame size formulas in `toxav.h`, e.g.
 * `MAX(width, abs(ystride)) * height`.
 */
namespace size_expr
{
  inline size_t max (size_t a, size_t b) { return std::max (a, b); }
  inline size_t abs (int32_t value) { return std::abs (value); }
}
