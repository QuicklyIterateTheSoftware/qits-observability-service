package eu.wohlben.qits.telemetry.rules;

import java.util.Locale;

/** Which side of a threshold is bad: {@code above} (the default) or {@code below}. */
public enum Direction {
  ABOVE,
  BELOW;

  /** The spelling the rule file and the API use. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The direction a file names, or null for anything else. */
  public static Direction parse(String value) {
    if (value == null) {
      return null;
    }
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "above" -> ABOVE;
      case "below" -> BELOW;
      default -> null;
    };
  }
}
