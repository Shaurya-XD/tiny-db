# TinyDB File Format v1

The database file is an array of 4096-byte pages. Page numbers are zero-based.
Page `n` starts at file byte offset `n × 4096`. All multibyte integers are
stored in big-endian order.

## Common page layout

Offsets are relative to the start of a page.

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 0 | 1 | Page type ID |
| 1 | 3 | Reserved, all zero in v1 |
| 4 | 4 | CRC32C, stored as an unsigned 32-bit bit pattern |
| 8 | 4088 | Type-specific payload |

| Type ID | Meaning |
| ---: | --- |
| 1 | Database file header |
| 2 | B+ tree internal page |
| 3 | B+ tree leaf page |
| 4 | Free-list page |

The CRC32C covers all 4096 bytes, with bytes 4–7 treated as zero during the
calculation. It covers the type ID, reserved bytes, and entire payload. The
reader verifies the checksum and rejects unknown page types and nonzero
reserved prefix bytes.

## Page 0 — Database file header

Page 0 has type ID `1`. It uses the common page CRC32C. The offsets below
are relative to the start of page 0.

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 8 | 4 | Magic `0x54494E59`, ASCII `TINY` |
| 12 | 4 | Format version, currently `1` |
| 16 | 4 | Page size, currently `4096` |
| 20 | 8 | Page count, including page 0 |
| 28 | 8 | Free-list head page number |
| 36 | 8 | Catalog root page number |
| 44 | 4052 | Reserved, all zero in v1 |

Page count is at least 1 and at most `Long.MAX_VALUE / 4096`. A zero
free-list head or catalog root means the reference is absent. A nonzero
reference must be in `1..pageCount-1`. The free-list head and catalog root
cannot refer to the same page.

A newly initialized header has `pageCount = 1`, `freeListHead = 0`,
and `catalogRootPage = 0`.

## Layouts to document as they are implemented

- Free pages and the free-list link
- B+ tree internal and leaf payloads
- WAL header and frames