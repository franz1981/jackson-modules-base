package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * Bean-typed values of a class the codec's package cannot name (setter
 * parameter, field, constructor parameter): plain Jackson's output.
 */
public class PrebakedInaccessibleTypesTest
{
    static class Hidden {
        public int v;
    }

    public static class BySetter {
        private Hidden h;

        public Hidden getH() {
            return h;
        }

        public void setH(Hidden h) {
            this.h = h;
        }
    }

    public static class ByField {
        public Hidden h;
        public int n;
    }

    public record ByCtor(Hidden h, int n) { }

    @TempDir
    Path dir;

    @Test
    public void sameOutputAsPlain() throws Exception {
        List<Class<?>> types = List.of(BySetter.class, ByField.class, ByCtor.class);
        Prebake.write(dir, JsonMapper.builder().build(), types);
        try (URLClassLoader owner = Prebake.owner(dir)) {
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper plain = JsonMapper.builder().build();
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            String json = "{\"h\":{\"v\":3},\"n\":4}";
            for (Class<?> bean : types) {
                String doc = (bean == BySetter.class) ? "{\"h\":{\"v\":3}}" : json;
                Class<?> type = Prebake.in(owner, bean);
                assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(doc, type))),
                        attempt(() -> bb.writeValueAsString(bb.readValue(doc, type))),
                        type.getSimpleName());
            }
        }
    }
}
