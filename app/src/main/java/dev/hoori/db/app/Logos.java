package dev.hoori.db.app;

import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.svg.Svg;
import dev.hoori.db.core.connection.Provider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * The logos of the kinds of server, from Devicon, parsed once, so that the atlas keeps their
 * rasters: in their colors, and in one color, which takes the color of where it is shown.
 */
final class Logos {

  // Read at the first use, on the app's thread: a few small files from the app's own JAR.
  private static final Map<Provider, Icon> COLORED = new EnumMap<>(Provider.class);
  private static final Map<Provider, Icon> PLAIN = new EnumMap<>(Provider.class);

  static {
    for (var provider : Provider.values()) {
      var name = provider.name().toLowerCase(Locale.ROOT);
      Svg logo = read(name + ".svg");
      // A logo of shapes in several colors has a plain one of its own, the others are one shape.
      Svg plain =
          Logos.class.getResource(name + "-plain.svg") == null ? logo : read(name + "-plain.svg");
      COLORED.put(provider, Icon.vector(logo, provider.displayName()));
      PLAIN.put(provider, Icon.vector(plain.monochrome(), provider.displayName()));
    }
  }

  private Logos() {}

  /** The logo in its own colors, made for a light ground. */
  static Icon of(Provider provider) {
    return COLORED.get(provider);
  }

  /** The logo in one color, the icon's. */
  static Icon plain(Provider provider) {
    return PLAIN.get(provider);
  }

  private static Svg read(String name) {
    try (var in = Logos.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("No logo " + name);
      }
      return Svg.parse(in.readAllBytes());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
