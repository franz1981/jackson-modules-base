package tools.jackson.module.blackbird;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * The codecs of a module from {@link BlackbirdModule#withPrebakedCodecs()},
 * and the record of their use. A bean's codec is the class its plan names,
 * from the bean's class loader or the one the module was given; one that is
 * missing, fails to load or initialize, has another base class or links other
 * classes than the bean's is not found (the bean stays stock). A
 * {@link VirtualMachineError} is rethrown.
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

    // The shipped codecs, through codecLoader or else the loader of the
    // bean's lookupClass. Any failure but the JVM's own is a miss.
    static StaticCodecs shipped(ClassLoader codecLoader) {
        return plan -> {
            try {
                ClassLoader loader = (codecLoader != null) ? codecLoader
                        : lookupClass(plan.beanClass()).getClassLoader();
                exportInternal(loader);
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

    // The class through whose loader withPrebakedCodecs() loads the codecs
    // of a bean class: that class, or this one for a class of the JDK
    // (bootstrap or platform loader), beside which no codec can be.
    static Class<?> lookupClass(Class<?> beanClass) {
        ClassLoader loader = beanClass.getClassLoader();
        return (loader == null || loader == ClassLoader.getPlatformClassLoader())
                ? PrebakedCodecs.class : beanClass;
    }

    // On the module path, a codec class (in the unnamed module of its loader)
    // extends the internal package, which Blackbird does not export: exported
    // to the loader a lookup goes through, before the class loads.
    static void exportInternal(ClassLoader loader) {
        Module blackbird = PrebakedCodecs.class.getModule();
        if (blackbird.isNamed()) {
            blackbird.addExports("tools.jackson.module.blackbird.internal", loader.getUnnamedModule());
        }
    }

    /** The distinct lookups so far, sorted by bean class name, direction, then not found first. */
    public List<Lookup> lookups() {
        List<Lookup> list = new ArrayList<>(_lookups);
        list.sort(PrebakedCodecs::order);
        return list;
    }

    // Not Comparator.comparing: on the JVM, its serializable lambdas load
    // ClassFile API classes that nothing else of a prebaked module loads.
    private static int order(Lookup a, Lookup b) {
        int c = a.beanClassName().compareTo(b.beanClassName());
        if (c == 0) {
            c = a.direction().compareTo(b.direction());
        }
        return (c != 0) ? c : Boolean.compare(a.found(), b.found());
    }

    /** One line for a log: how many of the distinct lookups found a prebaked codec. */
    public String summary() {
        List<Lookup> all = List.copyOf(_lookups);
        long found = all.stream().filter(Lookup::found).count();
        return "Blackbird prebaked codecs: " + found + " found, " + (all.size() - found)
                + " not found (distinct bean class and direction lookups)";
    }
}
