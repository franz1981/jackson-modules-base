package tools.jackson.module.afterburner.inject;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonApplyView;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonView;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.DatabindException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ser.BeanPropertyWriter;

import static org.junit.jupiter.api.Assertions.*;

// Verifies Afterburner's serializer-side bytecode injection runs end-to-end:
// PropertyAccessorCollector replaces each BeanPropertyWriter with an
// OptimizedBeanPropertyWriter subclass whose generated accessor reads the field
// directly instead of going through reflection. This is the only test in this
// module that touches the serializer side; deser-side injection is covered by
// MutatorSpecializationsTest.
public class SerializerInjectionTest extends AfterburnerInjectionTestBase
{
    public static class SerPojo {
        public int intField;
        public long longField;
        public boolean boolField;
        public String stringField;

        public SerPojo() { }

        public SerPojo(int i, long l, boolean b, String s) {
            intField = i; longField = l; boolField = b; stringField = s;
        }
    }

    public static class Part {
        @JsonView(String.class)
        public int number = 3;

        @JsonView(Integer.class)
        public int count = 4;
    }

    @JsonPropertyOrder({ "field", "fromGetter" })
    public static class Parts {
        @JsonApplyView(String.class)
        public Part field = new Part();

        @JsonApplyView(Integer.class)
        public Part getFromGetter() { return field; }
    }

    @Test
    public void appliesNestedViewsWithGeneratedFieldAndGetter() {
        Harness h = newHarness();
        Parts parts = new Parts();
        String json = h.mapper.writeValueAsString(parts);
        List<BeanPropertyWriter> writers = writersOf(h.serFor(Parts.class));
        assertEquals(2, writers.size());
        for (BeanPropertyWriter writer : writers) {
            assertTrue(isOptimizedWriter(writer), writer.getName());
        }
        String stock = new JsonMapper().writeValueAsString(parts);
        assertEquals("{\"field\":{\"number\":3},\"fromGetter\":{\"count\":4}}", stock);
        assertEquals(stock, json);
    }

    public static class ThrowingGetter {
        int calls;

        public Object getPart() {
            if (++calls == 1) {
                throw new SecurityException("from getter");
            }
            return new Part();
        }
    }

    @Test
    public void propagatesGetterFailureWithoutReadingTwice() {
        ThrowingGetter bean = new ThrowingGetter();
        DatabindException failure = assertThrows(DatabindException.class,
                () -> newHarness().mapper.writeValueAsString(bean));
        assertInstanceOf(SecurityException.class, failure.getCause());
        assertEquals(1, bean.calls);
    }

    @Test
    public void testWriterInjectionRuns() throws Exception
    {
        Harness h = newHarness();

        // Emit JSON through the optimized serializer and sanity-check the output.
        String json = h.mapper.writeValueAsString(new SerPojo(1, 2L, true, "x"));
        assertTrue(json.contains("\"intField\":1"));
        assertTrue(json.contains("\"longField\":2"));
        assertTrue(json.contains("\"boolField\":true"));
        assertTrue(json.contains("\"stringField\":\"x\""));

        // Every writer on the serializer side should be Afterburner-optimized.
        List<BeanPropertyWriter> writers = writersOf(h.serFor(SerPojo.class));
        assertEquals(4, writers.size());
        for (BeanPropertyWriter w : writers) {
            assertTrue(isOptimizedWriter(w),
                    "ser writer '" + w.getName() + "' not optimized (is "
                            + w.getClass().getName() + "); PropertyAccessorCollector"
                            + " did not run on this POJO");
        }
    }
}
