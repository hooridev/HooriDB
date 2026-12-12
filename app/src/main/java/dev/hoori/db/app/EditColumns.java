package dev.hoori.db.app;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.data.RowKey;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/** Maps a grid's fields to base table columns once, independent of the number of loaded rows. */
final class EditColumns {
  final Editable metadata;
  final RowKey key;
  private final int[] tableAt;
  private final int[] fieldAt;
  private final boolean inOrder;

  EditColumns(Editable metadata) {
    this.metadata = metadata;
    key = new RowKey(metadata.columns());
    inOrder = metadata.columns().equals(metadata.edited());
    tableAt = new int[metadata.edited().size()];
    fieldAt = new int[metadata.columns().size()];
    if (inOrder) {
      Arrays.setAll(tableAt, i -> i);
      return;
    }
    var index = new HashMap<Column, Integer>();
    for (int i = 0; i < fieldAt.length; i++) {
      index.putIfAbsent(metadata.columns().get(i), i);
    }
    Arrays.fill(fieldAt, -1);
    for (int i = 0; i < tableAt.length; i++) {
      var column = column(i);
      if (column == null) {
        tableAt[i] = -1;
      } else {
        int position = index.get(column);
        tableAt[i] = position;
        fieldAt[position] = i;
      }
    }
  }

  Column column(int field) {
    return metadata.edited().get(field);
  }

  int tableIndex(int field) {
    return tableAt[field];
  }

  /** Read just the columns requested by the key check. Changes take their own copy on staging. */
  List<Object> tableRow(List<Object> row) {
    if (inOrder) {
      return row;
    }
    return new AbstractList<>() {
      @Override
      public Object get(int index) {
        int field = fieldAt[index];
        return field < 0 ? Missing.FIELD : row.get(field);
      }

      @Override
      public int size() {
        return fieldAt.length;
      }
    };
  }
}
