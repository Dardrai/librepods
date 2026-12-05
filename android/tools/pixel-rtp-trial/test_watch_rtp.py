import struct
import unittest

from watch_rtp import EPOCH_US, HEADER, edges


def record(when, seq, ticks, au, *, truncated=False, drops=0, flags=0):
    payload = struct.pack(">BBHIIHH", 0x80, 0x60, seq, ticks, 0, 0xb000 | au, 0x1001) + b"\0"
    body = b"\x02" + struct.pack("<HHHH", 0x200b, len(payload) + 4, len(payload), 0x805) + payload
    kept = body[:15] if truncated else body
    return struct.pack(">IIIIQ", len(body), len(kept), flags, drops, EPOCH_US + when) + kept


class PacketPairs(unittest.TestCase):
    def test_skip_at_wrap_with_consecutive_audio(self):
        a = record(200000, 65531, 0xffffff00, 4095)
        b = record(280000, 4, 224, 0)
        self.assertEqual(list(edges(HEADER + a + b)), [(280000, 11, 0x805, 65531, 4, 8,
                                                        80000, 0, 480, 1, 0, 224, 0)])

    def test_filtered_ring_and_partial_tail(self):
        a = record(10000, 7, 65000, 23, truncated=True)
        b = record(20000, 8, 65480, 24, truncated=True, drops=1)
        c = record(30000, 9, 65960, 25, truncated=True)
        self.assertEqual(list(edges(HEADER + a + b + c[:-3])), [(20000, 11, 0x805, 7, 8, 0,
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


if __name__ == "__main__":
    unittest.main()
