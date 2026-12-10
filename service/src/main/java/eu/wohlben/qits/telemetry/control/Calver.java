package eu.wohlben.qits.telemetry.control;

/**
 * Orders two release versions ({@code YYYY.MMDD.HHMMSS}, so {@code 2026.1210.93919} is older than
 * {@code 2026.1210.140655}): dot-separated parts compared as numbers, a non-numeric part as text,
 * and a version that is a prefix of the other older. Never by string or by timestamp.
 */
public final class Calver {

  private Calver() {}

  /** Negative when {@code a} is older than {@code b}, zero when equal, positive when newer. */
  public static int compare(String a, String b) {
    String[] left = a.strip().split("\\.");
    String[] right = b.strip().split("\\.");
    for (int i = 0; i < Math.min(left.length, right.length); i++) {
      int c = part(left[i], right[i]);
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(left.length, right.length);
  }

  private static int part(String a, String b) {
    try {
      return Long.compare(Long.parseLong(a), Long.parseLong(b));
    } catch (NumberFormatException e) {
      return a.compareTo(b);
    }
  }
}
