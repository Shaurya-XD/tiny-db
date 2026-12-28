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

## Free pages

A free page has type ID `4` and uses the common page CRC32C. The offsets
below are relative to the start of the free page.

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 8 | 8 | Next free page number, or `0` at the end of the list |
| 16 | 4080 | Unused space, written as zeros |

Page 0 stores the free-list head. If the head is `0`, the list is empty.
Otherwise, each link must point to a free page in `1..pageCount-1`.
The list must terminate without a cycle and cannot contain the catalog root.

Freeing a page adds it to the head. Allocation removes the head before
extending the file. Freeing a page does not reduce the page count.

## B+ tree key encoding

Keys are compared in unsigned lexicographic byte order.

- `INTEGER` keys are eight big-endian bytes. The encoder flips the sign bit
  before writing the bytes so unsigned byte order matches signed integer order.
- `TEXT` keys are UTF-8. A zero byte is encoded as `00 FF`, and `00 00` ends
  the component. Text sorts by UTF-8 byte order without locale rules.
- A secondary-index key is the encoded indexed value followed by the encoded
  primary key. The schema supplies the component types. The primary key
  determines the order of entries with the same indexed value.

## B+ tree slotted payload

This layout is shared by B+ tree leaf and internal pages. Offsets in
this section are relative to the start of the 4088-byte page payload.

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 0 | 2 | Unsigned cell count |
| 2 | 2 | Unsigned start of the cell area |
| 4 | 8 | Nonnegative right link, with `0` representing an absent link |
| 12 | 2 per cell | Unsigned cell offsets in strictly increasing key order |

Each cell contains a 2-byte unsigned key length, a 2-byte unsigned value
length, the encoded key, and the value bytes. The key is nonempty. The
complete cell, including its length fields, is at most 960 bytes.

The slot directory grows toward higher offsets and the cell area grows
toward lower offsets. Live cells cannot overlap each other or the
directory. Deletion removes a slot and can leave unused bytes in the cell
area. Compaction packs the live cells and updates their slot offsets.

Leaf values contain row or index data. The right link points to the next leaf, with `0` ending the chain. Internal values are eight-byte child page numbers. The right link holds the last child, and an exact separator match routes to the child on its right.

## Write-ahead log

The WAL lives next to the database as `<database filename>.wal`. Multibyte fields use big-endian order.

### Header

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 0 | 4 | Magic `0x54445731`, ASCII `TDW1` |
| 4 | 4 | Database page size, `4096` |
| 8 | 8 | WAL generation salt |
| 16 | 4 | Header CRC32C |

### Frame

Frames start after the 20-byte header and occupy 4124 bytes each. The following offsets are relative to the frame start.

| Offset | Size (bytes) | Field |
| ---: | ---: | --- |
| 0 | 8 | Database page number |
| 8 | 8 | Committed database page count, with `0` marking an intermediate frame |
| 16 | 8 | WAL generation salt |
| 24 | 4 | Frame CRC32C |
| 28 | 4096 | Full database page image |

The header and frame CRC32C calculations treat their own checksum fields as zero. Recovery retains complete transactions through the last valid commit marker and truncates trailing uncommitted or invalid frames. Checkpoint writes the latest committed image of each page, syncs the database, then resets the WAL with a new generation salt.
