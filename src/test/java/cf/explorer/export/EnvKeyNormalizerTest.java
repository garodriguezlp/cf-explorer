package cf.explorer.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.export.EnvKeyNormalizer.Collision;
import cf.explorer.export.EnvKeyNormalizer.Mode;
import cf.explorer.export.EnvKeyNormalizer.Plan;
import cf.explorer.export.EnvKeyNormalizer.Rename;
import java.util.List;
import org.junit.jupiter.api.Test;

class EnvKeyNormalizerTest {
  @Test
  void validatesPosixShellIdentifiers() {
    assertTrue(EnvKeyNormalizer.isValidShellIdentifier("APP_ENV"));
    assertTrue(EnvKeyNormalizer.isValidShellIdentifier("truststore"));
    assertTrue(EnvKeyNormalizer.isValidShellIdentifier("_PRIVATE_1"));
    assertTrue(EnvKeyNormalizer.isValidShellIdentifier("_"));
    assertTrue(EnvKeyNormalizer.isValidShellIdentifier("a0"));

    assertFalse(EnvKeyNormalizer.isValidShellIdentifier(null));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier(""));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("1FOO"));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("my.app-url"));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("foo-bar"));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("foo bar"));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("foo/bar"));
    assertFalse(EnvKeyNormalizer.isValidShellIdentifier("caf\u00e9"));
  }

  @Test
  void normalizesInvalidKeysToSpringStyleAndLeavesValidIdentifiersUntouched() {
    assertEquals("APP_ENV", EnvKeyNormalizer.normalize("APP_ENV"));
    assertEquals("truststore", EnvKeyNormalizer.normalize("truststore"));
    assertEquals("_my_var_2", EnvKeyNormalizer.normalize("_my_var_2"));

    assertEquals("MY_APPURL", EnvKeyNormalizer.normalize("my.app-url"));
    assertEquals("SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE",
        EnvKeyNormalizer.normalize("spring.datasource.hikari.maximum-pool-size"));
    assertEquals("MY_LIST_0_NAME", EnvKeyNormalizer.normalize("my.list[0].name"));
    assertEquals("MY_LIST_0", EnvKeyNormalizer.normalize("my.list[0]"));
    assertEquals("APPNAME", EnvKeyNormalizer.normalize("app-name"));
    assertEquals("FOO_BAR", EnvKeyNormalizer.normalize("foo..bar"));
    assertEquals("FOO_BAR", EnvKeyNormalizer.normalize(".foo.bar."));
    assertEquals("_FOO_BAR", EnvKeyNormalizer.normalize("_foo.bar"));
    assertEquals("FOO_BAR_", EnvKeyNormalizer.normalize("foo.bar_"));
    assertEquals("FOO_BAR_BAZ_QUX", EnvKeyNormalizer.normalize("foo/bar:baz qux"));
    assertEquals("_123_APP", EnvKeyNormalizer.normalize("123.app"));
    assertEquals("---", EnvKeyNormalizer.normalize("---"));
    assertEquals("...", EnvKeyNormalizer.normalize("..."));
  }

  @Test
  void rawModeLeavesEveryKeyUnchangedWithNoRenamesOrCollisions() {
    Plan plan = EnvKeyNormalizer.plan(
        List.of("my.app-url", "MY_APPURL", "dup.key-a", "dup.keya"), Mode.RAW);

    assertEquals("my.app-url", plan.outputKeyFor("my.app-url"));
    assertEquals("MY_APPURL", plan.outputKeyFor("MY_APPURL"));
    assertEquals("dup.key-a", plan.outputKeyFor("dup.key-a"));
    assertEquals("dup.keya", plan.outputKeyFor("dup.keya"));
    assertFalse(plan.hasRenames());
    assertFalse(plan.hasCollisions());
  }

  @Test
  void detectsCollisionAgainstExistingValidShellKeyAndKeepsConflictingKeyUnchanged() {
    Plan plan = EnvKeyNormalizer.plan(
        List.of("MY_APPURL", "my.app-url", "spring.profiles.active"), Mode.NORMALIZED);

    assertEquals("MY_APPURL", plan.outputKeyFor("MY_APPURL"));
    assertEquals("my.app-url", plan.outputKeyFor("my.app-url"));
    assertEquals("SPRING_PROFILES_ACTIVE", plan.outputKeyFor("spring.profiles.active"));
    assertEquals(List.of(new Rename("spring.profiles.active", "SPRING_PROFILES_ACTIVE")),
        plan.renames());
    assertEquals(List.of(new Collision("my.app-url", "MY_APPURL")), plan.collisions());
  }

  @Test
  void detectsCollisionBetweenMultipleInvalidKeysAndKeepsAllConflictingKeysUnchanged() {
    Plan plan = EnvKeyNormalizer.plan(
        List.of("my.app-url", "my.appurl", "APP_ENV", "server.port"), Mode.NORMALIZED);

    assertEquals("APP_ENV", plan.outputKeyFor("APP_ENV"));
    assertEquals("SERVER_PORT", plan.outputKeyFor("server.port"));
    assertEquals("my.app-url", plan.outputKeyFor("my.app-url"));
    assertEquals("my.appurl", plan.outputKeyFor("my.appurl"));
    assertEquals(List.of(new Rename("server.port", "SERVER_PORT")), plan.renames());
    assertEquals(
        List.of(
            new Collision("my.app-url", "MY_APPURL"),
            new Collision("my.appurl", "MY_APPURL")),
        plan.collisions());
  }

  @Test
  void detectsThreeWayCollisionBetweenExistingValidKeyAndMultipleInvalidKeys() {
    Plan plan = EnvKeyNormalizer.plan(
        List.of("MY_APPURL", "my.app-url", "my.appurl"), Mode.NORMALIZED);

    assertEquals("MY_APPURL", plan.outputKeyFor("MY_APPURL"));
    assertEquals("my.app-url", plan.outputKeyFor("my.app-url"));
    assertEquals("my.appurl", plan.outputKeyFor("my.appurl"));
    assertTrue(plan.renames().isEmpty());
    assertEquals(
        List.of(
            new Collision("my.app-url", "MY_APPURL"),
            new Collision("my.appurl", "MY_APPURL")),
        plan.collisions());
  }
}
