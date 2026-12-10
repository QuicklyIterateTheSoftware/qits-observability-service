package eu.wohlben.qits.telemetry.control;

import java.util.regex.Pattern;

/**
 * Which application a repository's rules read the telemetry of (ticket qits-3215): the name the
 * deployer runs it AS, which the deployer stamps as {@code service.name} and the buffer files under
 * {@code _service/<application>}. In order:
 *
 * <ol>
 *   <li>{@code application:} in the repository's {@code deployments.yml} at the released tag;
 *   <li>else, on a docker release, the released image's last path segment — exactly what
 *       qits-deployments deploys an undeclared repository as: {@code PackageNames.applicationOf} in
 *       {@code components/qits-deployments/qits-deployments-service/deployments/src/main/java/eu/
 *       wohlben/qits/deployments/deployments/control/PackageNames.java}, fed the {@code packageName}
 *       of the same {@code SoftwareRelease} by {@code PdSoftwareReleaseSubscriber};
 *   <li>else the repository's name with its role suffix stripped ({@code qits-ci-service} → {@code
 *       qits-ci}, {@code qits-githost-goservice} → {@code qits-githost}), the repository grammar of
 *       the wrapper's CLAUDE.md ({@code <component>[-<modifier>]-[<language>]<role>}). A release
 *       event of a non-docker artifact arrives without an image name, and the image is named for
 *       the application by that same grammar; the docker event of the same version corrects it.
 * </ol>
 */
public final class RuleApplications {

  /** A trailing {@code -[<language>]<role>}. */
  static final Pattern ROLE_SUFFIX =
      Pattern.compile("-(?:go|java|js|ts|py|rs)?(?:service|frontend|app|daemon|oci|cli|lib|monorepo)$");

  private RuleApplications() {}

  /** The image's last path segment, as {@code PackageNames.applicationOf}; null when empty. */
  public static String ofPackage(String packageName) {
    if (packageName == null) {
      return null;
    }
    String trimmed = packageName.strip();
    int slash = trimmed.lastIndexOf('/');
    String segment = slash < 0 ? trimmed : trimmed.substring(slash + 1);
    return segment.isEmpty() ? null : segment;
  }

  /** The repository name without its role suffix (unchanged when it carries none). */
  public static String ofRepository(String repoName) {
    if (repoName == null) {
      return null;
    }
    String stripped = ROLE_SUFFIX.matcher(repoName.strip()).replaceFirst("");
    return stripped.isEmpty() ? repoName.strip() : stripped;
  }
}
