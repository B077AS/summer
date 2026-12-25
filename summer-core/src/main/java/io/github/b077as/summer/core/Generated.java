package io.github.b077as.summer.core;

/** The one place where the core looks a class up: the {@link Wiring} that the build made for an application, by its name. */
final class Generated {
    private Generated() { }

    static Wiring wiring(Class<?> app) {
        String name = app.getName().replace('$', '_') + "Wiring";
        try {
            return (Wiring) Class.forName(name, true, app.getClassLoader()).getConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            throw new WiringException(app.getName() + " cannot be started, there is no " + name + ". Is @App on it? If @App is on another class: "
                    + "Summer.run(ThatClass.class, args). If it is on this one, summer-processor did not run when it was compiled", e);
        } catch (IllegalAccessException e) {
            throw new WiringException("add this to module-info.java, or Summer cannot create " + name + ": exports " + app.getPackageName()
                    + " to " + Generated.class.getModule().getName() + ";", e);
        } catch (ReflectiveOperationException e) {
            throw new WiringException("cannot create " + name, e);
        }
    }
}
