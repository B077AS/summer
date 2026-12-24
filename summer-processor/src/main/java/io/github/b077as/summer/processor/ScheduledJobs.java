package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.scheduler.AtStartup;
import io.github.b077as.summer.scheduler.Cron;
import io.github.b077as.summer.scheduler.Daily;
import io.github.b077as.summer.scheduler.Every;
import io.github.b077as.summer.scheduler.Except;
import io.github.b077as.summer.scheduler.Job;
import io.github.b077as.summer.scheduler.Lock;
import io.github.b077as.summer.scheduler.Monthly;
import io.github.b077as.summer.scheduler.Overlap;
import io.github.b077as.summer.scheduler.Priority;
import io.github.b077as.summer.scheduler.Retry;
import io.github.b077as.summer.scheduler.Schedule;
import io.github.b077as.summer.scheduler.SkipMissed;
import io.github.b077as.summer.scheduler.Timeout;
import io.github.b077as.summer.scheduler.Weekly;

import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import java.lang.annotation.Annotation;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The scheduled methods and one-off job classes: checked here, so that a wrong time or a job that would never run does not build. */
final class ScheduledJobs {
    static final String PACKAGE = "io.github.b077as.summer.scheduler.";
    static final List<Class<? extends Annotation>> SCHEDULES = List.of(Every.class, Daily.class, Weekly.class, Monthly.class, Cron.class);
    static final List<Class<? extends Annotation>> BESIDE = List.of(Overlap.class, Lock.class, Retry.class, Timeout.class,
            SkipMissed.class, AtStartup.class, Job.class, Except.class, Priority.class);

    /** One job as the wiring registers it. {@code method} is null for a one-off job, {@code data} for a repeating one. */
    record Found(Node component, ExecutableElement method, TypeMirror data, String name, String schedule, String options) { }

    private ScheduledJobs() { }

    static boolean isScheduled(Element method) { return SCHEDULES.stream().anyMatch(a -> method.getAnnotation(a) != null); }

    static boolean isOneShot(Graph graph, TypeElement type) { return oneShotData(graph, type.asType()) != null; }

    /** The {@code D} of the {@code OneShot<D>} that a type extends, or null. */
    private static TypeMirror oneShotData(Graph graph, TypeMirror type) {
        for (TypeMirror t = type; t.getKind() == TypeKind.DECLARED; ) {
            DeclaredType declared = (DeclaredType) t;
            TypeElement element = (TypeElement) declared.asElement();
            if (element.getQualifiedName().contentEquals(PACKAGE + "OneShot")) {
                return declared.getTypeArguments().isEmpty() ? declared : declared.getTypeArguments().getFirst();
            }
            List<? extends TypeMirror> supers = graph.types.directSupertypes(t);
            if (supers.isEmpty()) break;
            t = supers.getFirst();
        }
        return null;
    }

    /** The jobs of one component, with those it inherits. */
    static List<Found> of(Graph graph, Node component) {
        List<Found> out = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        TypeElement type = component.typeElement;
        for (TypeElement t = type; t != null && !t.getQualifiedName().contentEquals("java.lang.Object"); t = parent(t)) {
            for (ExecutableElement m : ElementFilter.methodsIn(t.getEnclosedElements())) {
                if (!seen.add(m.getSimpleName() + "/" + m.getParameters().size())) continue;
                if (isScheduled(m)) repeating(graph, component, m, out);
                else if (BESIDE.stream().anyMatch(a -> m.getAnnotation(a) != null)) {
                    graph.error(m, "this does nothing without a schedule: add @Every, @Daily, @Weekly, @Monthly or @Cron");
                }
            }
        }
        TypeMirror data = oneShotData(graph, type.asType());
        if (data != null) oneShot(graph, component, data, out);
        else if (type.getAnnotation(Job.class) != null) graph.error(type, "@Job on a class is for a OneShot; a schedule goes on a method");
        return out;
    }

    private static TypeElement parent(TypeElement t) {
        return t.getSuperclass() instanceof DeclaredType d ? (TypeElement) d.asElement() : null;
    }

    private static void repeating(Graph graph, Node component, ExecutableElement m, List<Found> out) {
        if (m.getModifiers().contains(Modifier.STATIC)) graph.error(m, "a scheduled method cannot be static");
        if (!m.getParameters().isEmpty()) graph.error(m, "a scheduled method takes no parameters");
        if (m.getModifiers().contains(Modifier.ABSTRACT)) return;
        if (m.getModifiers().contains(Modifier.PRIVATE)
                || !m.getModifiers().contains(Modifier.PUBLIC) && !graph.samePackage(m)) {
            graph.error(m, "the wiring cannot call " + m + ": make it public");
        }
        List<String> written = new ArrayList<>();
        Every every = m.getAnnotation(Every.class);
        if (every != null) {
            String text = "every " + word(graph, m, every.value());
            if (!every.between().isEmpty()) text += " between " + word(graph, m, every.between());
            if (every.on().length > 0) text += " on " + days(every.on());
            written.add(text);
        }
        Daily daily = m.getAnnotation(Daily.class);
        if (daily != null) written.add("daily " + times(graph, m, daily.value()));
        Weekly weekly = m.getAnnotation(Weekly.class);
        if (weekly != null) written.add("weekly " + days(weekly.on()) + " " + times(graph, m, weekly.at()));
        Monthly monthly = m.getAnnotation(Monthly.class);
        if (monthly != null) {
            String day = monthly.day() == Monthly.LAST ? "last" : Integer.toString(monthly.day());
            written.add("monthly " + day + " " + times(graph, m, monthly.at()));
        }
        Cron cron = m.getAnnotation(Cron.class);
        if (cron != null) written.add("cron " + cron.value());
        if (written.size() != 1) {
            graph.error(m, "one schedule to a method: " + written);
            return;
        }
        String schedule;
        try {
            schedule = Schedule.parse(written.getFirst() + except(graph, m)).toString();
        } catch (IllegalArgumentException e) {
            graph.error(m, e.getMessage());
            return;
        }
        Job job = m.getAnnotation(Job.class);
        String name = job != null && !job.value().isEmpty() ? job.value()
                : kebab(component.typeElement.getSimpleName().toString()) + "." + kebab(m.getSimpleName().toString());
        StringBuilder options = options(graph, m, component.typeElement, job);
        boolean overlap = m.getAnnotation(Overlap.class) != null;
        if (overlap) {
            if (annotation(Retry.class, m, component.typeElement) != null) graph.error(m, "@Overlap and @Retry do not go together");
            if (annotation(Lock.class, m, component.typeElement) != null) graph.error(m, "@Overlap and @Lock do not go together");
            options.append(".overlap()");
        }
        if (m.getAnnotation(AtStartup.class) != null) options.append(".atStartup()");
        name(graph, m, name);
        out.add(new Found(component, m, null, name, schedule, options.toString()));
    }

    /** {@code @Except} as the end of the written schedule. */
    private static String except(Graph graph, ExecutableElement m) {
        if (m.getAnnotation(Except.class) == null) return "";
        List<String> names = new ArrayList<>();
        if (Annotations.value(Annotations.find(m, PACKAGE + "Except"), "value") instanceof List<?> list) {
            for (Object item : list) {
                if (!(((AnnotationValue) item).getValue() instanceof DeclaredType type)) continue;
                TypeElement days = (TypeElement) type.asElement();
                if (graph.components.stream().noneMatch(n -> isDaysOff(graph, n) && days.equals(n.typeElement))) {
                    graph.error(m, days.getSimpleName() + " is not a @Component of this application, so its days off are not known");
                }
                names.add(daysOffName(days));
            }
        }
        if (names.isEmpty()) graph.error(m, "@Except names no days off");
        return names.isEmpty() ? "" : " except " + String.join(",", names);
    }

    static boolean isDaysOff(Graph graph, Node n) {
        TypeElement days = graph.elements.getTypeElement(PACKAGE + "DaysOff");
        return n.kind == Node.Kind.COMPONENT && days != null && graph.types.isAssignable(n.type, days.asType());
    }

    static String daysOffName(TypeElement type) { return kebab(type.getSimpleName().toString()); }

    private static void oneShot(Graph graph, Node component, TypeMirror data, List<Found> out) {
        TypeElement type = component.typeElement;
        Job job = type.getAnnotation(Job.class);
        String name = job != null && !job.value().isEmpty() ? job.value() : kebab(type.getSimpleName().toString());
        name(graph, type, name);
        if (!(data instanceof DeclaredType d) || !d.getTypeArguments().isEmpty() || !(d.asElement() instanceof TypeElement element)
                || element.getQualifiedName().contentEquals(PACKAGE + "OneShot")
                || element.getQualifiedName().contentEquals("java.lang.Object")) {
            graph.error(type, "a OneShot names one plain class for its data: OneShot<Closure>. Wrap a list or a map in a record");
            return;
        }
        if (!graph.canSee(element)) graph.error(type, element.getQualifiedName() + " is not visible to the generated wiring: make it public");
        out.add(new Found(component, null, data, name, null, options(graph, type, null, job).toString()));
    }

    /** What applies to both kinds. A method's own annotation wins over its class's. */
    private static StringBuilder options(Graph graph, Element at, TypeElement type, Job job) {
        StringBuilder options = new StringBuilder(PACKAGE + "JobOptions.NONE");
        Lock lock = annotation(Lock.class, at, type);
        if (lock != null) {
            if (lock.value().isBlank() || lock.value().length() > 200) graph.error(at, "a lock name is 1 to 200 characters");
            options.append(".lock(").append(WiringWriter.quote(lock.value())).append(')');
        }
        Retry retry = annotation(Retry.class, at, type);
        if (retry != null) {
            if (retry.times() < 1 || retry.times() > 100) graph.error(at, "@Retry(times) is 1 to 100");
            duration(graph, at, retry.after());
            options.append(".retry(").append(retry.times()).append(", ").append(WiringWriter.quote(retry.after())).append(')');
        }
        Timeout timeout = annotation(Timeout.class, at, type);
        if (timeout != null) {
            duration(graph, at, timeout.value());
            options.append(".timeout(").append(WiringWriter.quote(timeout.value())).append(')');
        }
        Priority priority = annotation(Priority.class, at, type);
        if (priority != null) options.append(".priority(").append(priority.value()).append(')');
        if (annotation(SkipMissed.class, at, type) != null) options.append(".skipMissed()");
        if (job != null && !job.formerly().isEmpty()) options.append(".formerly(").append(WiringWriter.quote(job.formerly())).append(')');
        return options;
    }

    private static <A extends Annotation> A annotation(Class<A> kind, Element at, TypeElement type) {
        A own = at.getAnnotation(kind);
        return own != null || type == null ? own : type.getAnnotation(kind);
    }

    private static void duration(Graph graph, Element at, String text) {
        try {
            if (Converters.DURATION.parse().apply(text).isPositive()) return;
        } catch (RuntimeException e) {
            // reported below
        }
        graph.error(at, "'" + text + "' is not " + Converters.DURATION.expected());
    }

    private static void name(Graph graph, Element at, String name) {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,149}")) {
            graph.error(at, "'" + name + "' cannot name a job: letters, digits, dots, - and _, at most 150");
        }
    }

    /** A part of the written schedule: a space in it would shift the parts after it. */
    private static String word(Graph graph, Element at, String text) {
        if (text.isEmpty() || text.chars().anyMatch(c -> Character.isWhitespace(c) || c == ',')) graph.error(at, "'" + text + "' is not a time or a duration");
        return text;
    }

    private static String times(Graph graph, Element at, String[] times) {
        if (times.length == 0) graph.error(at, "say at what time");
        StringJoiner out = new StringJoiner(",");
        for (String time : times) out.add(word(graph, at, time));
        return out.toString();
    }

    private static String days(DayOfWeek[] days) {
        return Stream.of(days).map(d -> d.name().substring(0, 3).toLowerCase(Locale.ROOT)).collect(Collectors.joining(","));
    }

    private static String kebab(String name) {
        return name.replaceAll("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "-").toLowerCase(Locale.ROOT);
    }
}
