// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * What one look at a service found: the new items, in the order they are to be sent, and the place
 * to save once they have all been sent.
 *
 * @param items the items to send, oldest first
 * @param place the saved place after these items (a cursor, a token, an offset), or null to keep
 *     the place as it is
 * @param more whether more is waiting after this page: the poll reads the next page at once
 * @param lease the working memory that counts what the page holds, or null (see {@link #holding})
 */
public record Page(List<Item> items, JsonNode place, boolean more, MemoryLease lease) {
  public Page {
    items = List.copyOf(items);
  }

  /** A page that holds no working memory of the plugin's. */
  public Page(List<Item> items, JsonNode place, boolean more) {
    this(items, place, more, null);
  }

  /**
   * The same page, with the working memory the plugin reserved for its items and its place. Without
   * it they are counted by nobody from the moment the poll returns until they are sent and saved.
   * The poll gives the lease up: the trigger grows it by the engine's copies of the items and
   * closes it once the items are sent and the place is saved, or when that fails. So do not close
   * it, as a {@code try (lease)} around the {@code return} would; a poll that throws before it
   * returns the page still closes its own.
   */
  public Page holding(MemoryLease lease) {
    return new Page(items, place, more, lease);
  }

  /** The last page of a poll. */
  public static Page last(List<Item> items, JsonNode place) {
    return new Page(items, place, false);
  }

  /** A page with more after it. */
  public static Page more(List<Item> items, JsonNode place) {
    return new Page(items, place, true);
  }

  /**
   * One item to send.
   *
   * @param key what tells this item from the others at the same place (an id, an update number): an
   *     item sent whose place could not be saved yet is not sent again when the page is read again
   * @param output the output it leaves by
   * @param payload the message's payload
   * @param attachments the message's attachments: for a large body, one made from the answer's
   *     working memory without a copy ({@link KitAnswer#attachment})
   */
  public record Item(String key, String output, JsonNode payload, List<Attachment> attachments) {
    public Item {
      attachments = List.copyOf(attachments);
    }

    /** An item with no attachment. */
    public Item(String key, String output, JsonNode payload) {
      this(key, output, payload, List.of());
    }

    /** An item that leaves by {@code out}. */
    public static Item of(String key, JsonNode payload) {
      return new Item(key, "out", payload);
    }

    /** The same item with one more attachment. */
    public Item with(Attachment attachment) {
      List<Attachment> more = new java.util.ArrayList<>(attachments);
      more.add(attachment);
      return new Item(key, output, payload, more);
    }
  }
}
