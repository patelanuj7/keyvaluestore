package io.github.patelanuj7.keyvaluestore.store;

import java.util.Objects;

/**
 * Configuration for a {@link DurableKvStore}. Build one with {@link #builder()}.
 *
 * @param limits key and value size limits
 * @param walSegmentBytes size at which the WAL rolls over to a new segment
 */
public record StoreOptions(KeyValueLimits limits, long walSegmentBytes) {

  /** Default WAL segment size: 64 MiB. */
  public static final long DEFAULT_WAL_SEGMENT_BYTES = 64L * 1024 * 1024;

  public StoreOptions {
    Objects.requireNonNull(limits, "limits");
    if (walSegmentBytes < 1024) {
      throw new IllegalArgumentException("walSegmentBytes must be >= 1024: " + walSegmentBytes);
    }
  }

  public static StoreOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link StoreOptions}. */
  public static final class Builder {
    private KeyValueLimits limits = KeyValueLimits.DEFAULT;
    private long walSegmentBytes = DEFAULT_WAL_SEGMENT_BYTES;

    private Builder() {}

    public Builder limits(KeyValueLimits limits) {
      this.limits = limits;
      return this;
    }

    public Builder walSegmentBytes(long walSegmentBytes) {
      this.walSegmentBytes = walSegmentBytes;
      return this;
    }

    public StoreOptions build() {
      return new StoreOptions(limits, walSegmentBytes);
    }
  }
}
