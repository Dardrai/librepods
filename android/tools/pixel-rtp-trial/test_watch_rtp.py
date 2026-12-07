import struct
import unittest

from watch_rtp import COLUMNS, EPOCH_US, HEADER, au_headers, edges


def record(when, seq, ticks, au=0, *, truncated=False, drops=0, flags=0, units=None, captured=None):
    if units is None:
        units = [(au, 1)]
    payload = struct.pack(">BBHII", 0x80, 0x60, seq, ticks, 0) + b"".join(
        struct.pack(">HH", 0xb000 | counter, 0x1000 | size) + bytes(size) for counter, size in units)
    body = b"\x02" + struct.pack("<HHHH", 0x200b, len(payload) + 4, len(payload), 0x805) + payload
    kept = body[:15] if truncated else body[:captured] if captured is not None else body
    return struct.pack(">IIIIQ", len(body), len(kept), flags, drops, EPOCH_US + when) + kept


def rows(data):
    result = []
    for edge in edges(data):
        assert len(edge) == len(COLUMNS)
        result.append(dict(zip(COLUMNS, edge)))
    return result


class PacketPairs(unittest.TestCase):
    def test_skip_at_wrap_with_consecutive_audio(self):
        a = record(200000, 65531, 0xffffff00, 4095)
        b = record(280000, 4, 224, 0)
        self.assertEqual([edge[:13] for edge in edges(HEADER + a + b)], [(280000, 11, 0x805, 65531, 4, 8,
                                                        80000, 0, 480, 1, 0, 224, 0)])

    def test_filtered_ring_and_partial_tail(self):
        a = record(10000, 7, 65000, 23, truncated=True)
        b = record(20000, 8, 65480, 24, truncated=True, drops=1)
        c = record(30000, 9, 65960, 25, truncated=True)
        self.assertEqual([edge[:13] for edge in edges(HEADER + a + b + c[:-3])], [(20000, 11, 0x805, 7, 8, 0,
                                                                   10000, 0, None, None, 1, None, None)])

    def test_no_invented_gap_across_files_or_inbound_records(self):
        a = record(0, 1, 480, 1)
        b = record(10000, 2, 960, 2, flags=1)
        c = record(60000, 6, 2880, 6)
        self.assertEqual(list(edges(HEADER + a + b)) + list(edges(HEADER + c)), [])

    def test_fragmented_pdu_cannot_join_disconnected_observations(self):
        a = record(0, 1, 480, 1)
        fragment = bytearray(record(10000, 2, 960, 2))
        struct.pack_into("<H", fragment, 24+5, 80)  # L2CAP needs another ACL fragment.
        c = record(20000, 3, 1440, 3)
        d = record(30000, 4, 1920, 4)
        self.assertEqual([(edge[3], edge[4]) for edge in edges(HEADER + a + fragment + c + d)], [(3, 4)])
        for kept in (0, 1, 5):
            short = fragment[:24+kept]
            struct.pack_into(">I", short, 4, kept)
            self.assertEqual([(edge[3], edge[4]) for edge in edges(HEADER + a + short + c + d)], [(3, 4)])

    def test_tahoe_repeated_headers_and_millisecond_clock(self):
        # Observed header/length patterns, with synthetic zero bytes in every coded AU.
        a = record(0, 1, 372, units=[(1, 4), (2, 4), (3, 295)])
        b = record(30000, 2, 402, units=[(4, 300), (5, 308), (6, 306)])
        item = rows(HEADER + a + b)[0]
        self.assertEqual((item["previous_au_count"], item["au_count"], item["au_step"]), (3, 3, 3))
        self.assertEqual((item["au_valid"], item["au_complete"], item["au_internal_gaps"]), (1, 1, 0))
        self.assertEqual((item["timestamp_samples_match"], item["timestamp_media_ms_match"],
                          item["timestamp_host_ms_match"]), (0, 1, 1))
        c = record(60000, 3, 432, units=[(7, 307), (8, 292)])
        item = rows(HEADER + b + c)[0]
        self.assertEqual((item["previous_au_count"], item["au_count"], item["receiver_au_step"]), (3, 2, 3))
        self.assertEqual(item["timestamp_media_ms_match"], 1)  # Previous grouping, not current pair.

    def test_sample_clock_and_raw_twelve_bit_vs_receiver_eleven_bit_wraps(self):
        a = record(0, 65535, 0xfffffc00, units=[(2047, 307), (2048, 292)])
        b = record(20000, 0, (0xfffffc00 + 960) & 0xffffffff, units=[(2049, 241), (2050, 312)])
        item = rows(HEADER + a + b)[0]
        self.assertEqual((item["au"], item["receiver_au"], item["au_step"], item["receiver_au_step"]),
                         (2049, 1, 2, 2))
        self.assertEqual((item["timestamp_samples_match"], item["timestamp_media_ms_match"]), (1, 0))
        for last, first, raw_step in ((2047, 0, 2049), (4095, 0, 1), (2047, 2048, 1)):
            item = rows(HEADER + record(0, 1, 0, last) + record(10000, 2, 480, first))[0]
            self.assertEqual((item["au_step"], item["receiver_au_step"]), (raw_step, 1))
            self.assertEqual(item["timestamp_samples_match"], 1)

    def test_partial_headers_are_unknown_not_malformed(self):
        a = record(0, 1, 0, units=[(1, 10), (2, 20)])
        partial = record(20000, 2, 20, units=[(3, 10), (4, 20)], captured=25)
        item = rows(HEADER + a + partial)[0]
        self.assertEqual((item["au"], item["au_single"], item["au_complete"]), (3, 0, 0))
        self.assertIsNone(item["au_valid"])
        self.assertIsNone(item["au_count"])
        self.assertIsNone(item["timestamp_media_ms_match"])
        # A filtered single-AU record can retain enough header bytes to establish its layout.
        single = record(20000, 2, 20, 3, captured=25)
        item = rows(HEADER + a + single)[0]
        self.assertEqual((item["au_valid"], item["au_count"], item["au_single"], item["au_complete"]),
                         (1, 1, 1, 0))

    def test_partial_headers_reject_observed_invalid_tags(self):
        for prefix in (b"\xa0", b"\xa0\x16", b"\xb0\x16\x20"):
            with self.subTest(prefix=prefix):
                self.assertEqual(au_headers(prefix, 5)["valid"], 0)
        for prefix in (b"", b"\xb0", b"\xb0\x16", b"\xb0\x16\x10"):
            with self.subTest(prefix=prefix):
                self.assertIsNone(au_headers(prefix, 5)["valid"])

    def test_invalid_framing_and_internal_gaps_are_visible(self):
        valid = struct.pack(">HH", 0xb9ab, 0x1133) + bytes(307)
        for payload, declared in ((valid + b"\x00", len(valid) + 1),
                                  (valid[:-1], len(valid) - 1),
                                  (b"\xb0\x01\x10\x00", 4),
                                  (valid + struct.pack(">HH", 0xa9ac, 0x1001) + b"\0", len(valid) + 5),
                                  (valid + b"\0", len(valid))):
            with self.subTest(length=len(payload), declared=declared):
                self.assertEqual(au_headers(payload, declared)["valid"], 0)
        a = record(0, 1, 0, units=[(1, 1), (3, 1)])
        b = record(20000, 2, 20, units=[(4, 1), (5, 1)])
        item = rows(HEADER + a + b)[0]
        self.assertIsNone(item["timestamp_media_ms_match"])
        item = rows(HEADER + record(0, 1, 0, 0) + a)[0]
        self.assertEqual(item["au_internal_gaps"], 1)

    def test_unreadable_packet_on_same_cid_breaks_neighbors(self):
        a = record(0, 1, 0, 1)
        unreadable = bytearray(record(10000, 2, 480, 2))
        unreadable[24 + 9] = 0x81
        c = record(20000, 3, 960, 3)
        d = record(30000, 4, 1440, 4)
        self.assertEqual([(edge[3], edge[4]) for edge in edges(HEADER + a + unreadable + c + d)], [(3, 4)])

    def test_inconsistent_original_acl_length_breaks_neighbors(self):
        a = record(0, 1, 0, 1)
        c = record(20000, 3, 960, 3)
        d = record(30000, 4, 1440, 4)
        for captured in (None, 25):
            with self.subTest(captured=captured):
                # The declared ACL/L2CAP and AU lengths agree with each other,
                # but overstate the original packet. Those missing bytes cannot
                # be inferred to exist merely because a record looks filtered.
                bad = bytearray(record(10000, 2, 480, 2, captured=captured))
                for offset in (24 + 3, 24 + 5):
                    struct.pack_into("<H", bad, offset, struct.unpack_from("<H", bad, offset)[0] + 10)
                struct.pack_into(">H", bad, 24 + 23, 0x100b)
                self.assertEqual([(edge[3], edge[4]) for edge in edges(HEADER + a + bad + c + d)], [(3, 4)])
        # A filtered record with the correct original length still joins its neighbors.
        filtered = record(10000, 2, 480, 2, captured=25)
        item = rows(HEADER + a + filtered)[0]
        self.assertEqual((item["au_valid"], item["au_count"], item["au_complete"]), (1, 1, 0))


if __name__ == "__main__":
    unittest.main()
