package cc.nodemc.textfx.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TextEffects {
    List<String> ids();
    Optional<String> color(String id, boolean animated);
    boolean isAnimatedFor(UUID viewer);
    String miniMessage(String template, boolean animated);
    String componentJson(String template, UUID viewer);
    String legacy(String template, boolean animated);
}
