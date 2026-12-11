package tools.jackson.module.blackbird;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * The codecs of a module from {@link BlackbirdModule#withPrebakedCodecs()},
 * and the record of their use. A bean's codec is the class its plan names,
 * from the module's class loader; one that is missing, fails to load or
 * initialize, has another base class or links other classes than the bean's
 * is not found (the bean stays stock). A {@link VirtualMachineError} is rethrown.
 *
 * @since 3.4
 */
public final class PrebakedCodecs
{
    /** The side of a bean a codec handles. */
    public enum Direction { SERIALIZER, DESERIALIZER }

    /**
     * One lookup, made when databind creates the (de)serializer of a bean (or
     * builder) class, not per value. {@code found}: a shipped codec class for
     * it loaded and its instance is that (de)serializer, which databind may
     * still adapt to a property (for example {@code @JsonFormat(shape = ARRAY)}).
     */
    public record Lookup(String beanClassName, Direction direction, boolean found) {}

    private final Set<Lookup> _lookups = ConcurrentHashMap.newKeySet();

    PrebakedCodecs() { }

    // Records every lookup here; only the module keeps the source's loader.
    StaticCodecs recording(StaticCodecs source) {
        return plan -> {
            Object codec = source.codec(plan);
            _lookups.add(new Lookup(plan.beanClass().getName(), plan.direction(), codec != null));
            return codec;
        };
    }

    // The shipped codecs visible to the loader; any failure but the JVM's own is a miss.
    static StaticCodecs shipped(ClassLoader loader) {
        exportInternal(loader);
        return plan -> {
            try {
                return plan.instantiate(Class.forName(plan.className(), false, loader));
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) {
                CodegenDebug.log(() -> plan.direction() + " no prebaked codec "
                        + plan.className() + ": " + e);
                return null;
            }
        };
    }

    // On the module path, codec classes (in unnamed modules) need the
    // internal package, which Blackbird does not export.
    static void exportInternal(ClassLoader loader) {
        Module blackbird = PrebakedCodecs.class.getModule();
        for (ClassLoader l = loader; blackbird.isNamed() && l != null; l = l.getParent()) {
            blackbird.addExports("tools.jackson.module.blackbird.internal", l.getUnnamedModule());
        }
    }

    /** The distinct lookups so far, sorted by bean class name, direction, then not found first. */
    public List<Lookup> lookups() {
        List<Lookup> list = new ArrayList<>(_lookups);
        list.sort(Comparator.comparing(Lookup::beanClassName)
                .thenComparing(Lookup::direction).thenComparing(Lookup::found));
        return list;
    }

    /** One line for a log: how many of the distinct lookups found a prebaked codec. */
    public String summary() {
        List<Lookup> all = List.copyOf(_lookups);
        long found = all.stream().filter(Lookup::found).count();
        return "Blackbird prebaked codecs: " + found + " found, " + (all.size() - found)
                + " not found (distinct bean class and direction lookups)";
    }
}
