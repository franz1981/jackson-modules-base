package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * Beans of every kind get the codecs Blackbird plans for them, with no rule
 * of the generator's own: abstract classes, interfaces, Kotlin classes, JDK
 * classes. Each gives plain Jackson's output.
 */
public class PrebakedEligibilityTest
{
    public abstract static class Shape {
        public int getSides() {
            return 4;
        }
    }

    public static class Square extends Shape {
        public int getLen() {
            return 2;
        }
    }

    public interface Named {
        String getName();
    }

    public static class Person implements Named {
        @Override
        public String getName() {
            return "p";
        }

        public int getAge() {
            return 3;
        }
    }

    public static class IntStringDeser {
        @JsonDeserialize(using = StringDeserializer.class)
        public int n;
        public int m;
    }

    @TempDir
    Path dir;

    @Test
    public void everyKindGivesPlainOutput() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Shape.class, Square.class,
                Named.class, Person.class, GenerateModels.KotlinLike.class, IntStringDeser.class,
                StackTraceElement.class, Thread.class, java.awt.Point.class));
        try (URLClassLoader loader = Prebake.loader(dir)) {
            BlackbirdModule module = Prebake.module(loader);
            ObjectMapper plain = JsonMapper.builder().build();
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            Thread thread = new Thread("t");
            List<Function<ObjectMapper, Callable<?>>> cases = List.of(
                    m -> () -> m.writerFor(Shape.class).writeValueAsString(new Square()),
                    m -> () -> m.writeValueAsString(new Square()),
                    m -> () -> m.writerFor(Named.class).writeValueAsString(new Person()),
                    m -> () -> m.writeValueAsString(m.readValue("{\"k\":3}", GenerateModels.KotlinLike.class)),
                    m -> () -> m.readValue("{\"n\":5,\"m\":1}", IntStringDeser.class).n,
                    m -> () -> m.readValue("{\"n\":\"5\",\"m\":1}", IntStringDeser.class).n,
                    m -> () -> m.writeValueAsString(new StackTraceElement("C", "m", "F", 1)),
                    m -> () -> m.writeValueAsString(thread),
                    m -> () -> m.writeValueAsString(new java.awt.Point(1, 2)),
                    m -> () -> m.readValue("{\"x\":1,\"y\":2}", java.awt.Point.class));
            for (int i = 0; i < cases.size(); i++) {
                String expected = attempt(cases.get(i).apply(plain));
                String actual = attempt(cases.get(i).apply(bb));
                assertEquals(expected, actual, "case " + i);
            }
            List<Lookup> lookups = module.prebakedCodecs().lookups();
            for (String found : List.of("Shape SERIALIZER", "Square SERIALIZER", "Named SERIALIZER",
                    "KotlinLike SERIALIZER", "KotlinLike DESERIALIZER", "IntStringDeser DESERIALIZER",
                    "StackTraceElement SERIALIZER", "Thread SERIALIZER", "Point SERIALIZER",
                    "Point DESERIALIZER")) {
                assertTrue(lookups.stream().anyMatch(l -> l.found()
                        && (l.beanClassName().replaceAll(".*[.$]", "") + " " + l.direction()).equals(found)),
                        found + ": " + lookups);
            }
        }
    }
}
