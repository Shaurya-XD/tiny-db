package dev.tinydb.storage;

import dev.tinydb.common.CorruptionException;

/** Identifies how an on-disk page payload should be interpreted. */
public enum PageType {
  HEADER(1),
  BTREE_INTERNAL(2),
  BTREE_LEAF(3),
  FREE(4);

  private final int id;

  PageType(int id) {
    this.id = id;
  }

  int id() {
    return id;
  }

  static PageType fromId(int id) {
    for (PageType type : values()) {
      if (type.id == id) {
        return type;
      }
    }
    throw new CorruptionException("Unknown page type: " + id);
  }
}
