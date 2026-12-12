package dev.hoori.db.core.connection;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * What the app remembers of its layout on this machine, kept in {@link UiStateStore#FILE}: the
 * window's placement as opaque text from the UI framework, the sidebar's width, custom table
 * layouts and the statement log's open state, height and detail split. Missing scalar fields are null.
 */
public record UiState(
    String window,
    Float sidebar,
    Boolean logOpen,
    Float logHeight,
    Float logDetail,
    List<Grid> grids) {

  public static final UiState EMPTY = new UiState(null, null, null, null, null);

  // Keep the most recently adjusted tables within the UI file's size budget.
  static final int MAX_GRIDS = 32;

  /** A table's columns in display order. Hidden indexes and widths refer to the original order. */
  public record Grid(
      UUID key, List<Integer> order, List<Integer> hidden, int frozen, List<Float> widths) {
    public static final int MAX_COLUMNS = 512;

    public Grid {
      Objects.requireNonNull(key);
      order = List.copyOf(order);
      hidden = List.copyOf(hidden);
      widths = List.copyOf(widths);
      int size = order.size();
      if (size == 0
          || size > MAX_COLUMNS
          || widths.size() != size
          || widths.stream().anyMatch(w -> !(w == -1f || w > 0 && w <= 100_000))) {
        throw new IllegalArgumentException("Invalid grid widths");
      }
      if (!indexes(order, size)
          || !indexes(hidden, size)
          || hidden.size() >= size
          || frozen < 0
          || frozen > size - hidden.size()) {
        throw new IllegalArgumentException("Invalid grid columns");
      }
    }

    private static boolean indexes(List<Integer> indexes, int size) {
      return new HashSet<>(indexes).size() == indexes.size()
          && indexes.stream().allMatch(i -> i >= 0 && i < size);
    }
  }

  public UiState(String window, Float sidebar, Boolean logOpen, Float logHeight, Float logDetail) {
    this(window, sidebar, logOpen, logHeight, logDetail, List.of());
  }

  public UiState {
    grids = List.copyOf(grids);
    if (grids.size() > MAX_GRIDS) {
      throw new IllegalArgumentException("Too many table layouts");
    }
    if (sidebar != null && !validSize(sidebar)) {
      throw new IllegalArgumentException("sidebar must be finite and not negative");
    }
    if (logHeight != null && !validSize(logHeight)) {
      throw new IllegalArgumentException("logHeight must be finite and not negative");
    }
    if (logDetail != null && !validDetail(logDetail)) {
      throw new IllegalArgumentException("logDetail must be finite and between 0 and 1");
    }
  }

  static boolean validSize(float value) {
    return Float.isFinite(value) && value >= 0f;
  }

  static boolean validDetail(float value) {
    return Float.isFinite(value) && value >= 0f && value <= 1f;
  }

  public UiState withWindow(String window) {
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, grids);
  }

  public UiState withSidebar(Float sidebar) {
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, grids);
  }

  public UiState withLogOpen(Boolean logOpen) {
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, grids);
  }

  public UiState withLogHeight(Float logHeight) {
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, grids);
  }

  public UiState withLogDetail(Float logDetail) {
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, grids);
  }

  public UiState withGrid(Grid grid) {
    var updated = new ArrayList<>(grids);
    updated.removeIf(old -> old.key().equals(grid.key()));
    updated.addFirst(grid);
    if (updated.size() > MAX_GRIDS) {
      updated.removeLast();
    }
    return new UiState(window, sidebar, logOpen, logHeight, logDetail, updated);
  }

  public UiState withoutGrid(UUID key) {
    return new UiState(
        window,
        sidebar,
        logOpen,
        logHeight,
        logDetail,
        grids.stream().filter(grid -> !grid.key().equals(key)).toList());
  }
}
