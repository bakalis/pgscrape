package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;

/**
 * One difference between two structures, with what it costs to remove it.
 *
 * @param text names the object and what differs
 * @param destructive drop or rewrite, or null if nothing is lost
 * @param impossible why there is no SQL for it, or null
 */
public record Change(String text, Locks locks, String destructive, String impossible) {

  /** Null if the settings allow it. */
  public String notAllowed(JobConfig.Diff settings) {
    String needs = "";
    if (locks.compareTo(settings.locks()) > 0) {
      needs = "diff.locks: " + locks.name().toLowerCase();
    }
    if (destructive != null && !settings.allows(destructive)) {
      needs += (needs.isEmpty() ? "" : " and ") + "diff.allow_destructive: [" + destructive + "]";
    }
    return needs.isEmpty() ? null : text + ". It needs " + needs + ".";
  }

  /** For the report, with what it does to others. */
  public String line() {
    String label =
        switch (locks) {
          case NONE -> "";
          case BRIEF -> "brief lock";
          case ANY -> "long lock";
        };
    if (destructive != null) {
      label += (label.isEmpty() ? "" : ", ") + destructive;
    }
    return text + (label.isEmpty() ? "" : " (" + label + ")");
  }
}
