/*
 * The check harness of driver_tests.groovy, in a class of its own so that harness_tests.groovy can test it.
 *
 * A failed check is reported twice: once for people (FAIL and the message) and once for tests/mutation/judge.py,
 * as one line of JSON:
 *
 *     @@FAIL {"check":"...","kind":"assertion","type":"BehaviourFailure","message":"...","at":"..."}
 *
 * kind "assertion": expect() was false, so the driver ran and did something else than the test asks for.
 * kind "exception": anything else that was thrown, a plain Groovy assert included. Nothing was observed, so
 *                   a mutant that only does this is not proof that a test guards the behaviour.
 */
import groovy.json.JsonOutput
import java.lang.reflect.InvocationTargetException
import org.codehaus.groovy.runtime.InvokerInvocationException

/** Only expect() throws this. */
class BehaviourFailure extends AssertionError {
    BehaviourFailure(String message) { super((Object) message) }
}

class CheckHarness {
    int checks = 0
    List<String> failed = []
    PrintStream out = System.out

    void check(String name, Closure body) {
        checks++
        try {
            body.call()
        } catch (Throwable thrown) {
            Throwable t = unwrap(thrown)
            boolean assertion = t instanceof BehaviourFailure
            failed << "${name}: ${assertion ? '' : t.class.name + ': '}${t.message}".toString()
            out.println "FAIL  ${name}\n        ${assertion ? '' : '[' + t.class.name + '] '}${t.message}"
            out.println "@@FAIL " + JsonOutput.toJson([check: name, kind: assertion ? "assertion" : "exception",
                                                      type: t.class.name, message: "${t.message}".toString(), at: where(t)])
        }
    }

    void expect(Object condition, String message) {    // null is a failed expectation, not an exception
        if (!condition) throw new BehaviourFailure(message)
    }

    /** Prints the summary and returns the exit code of the run. */
    int summary(String driver) {
        out.println ""
        out.println "  harness : HubitatDriverStub (no hub, no plug)"
        out.println "  driver  : ${driver}"
        out.println "  result  : ${checks - failed.size()}/${checks} checks passed"
        if (failed) {
            out.println ""
            failed.each { out.println "  - ${it}" }
        }
        failed ? 1 : 0
    }

    /** Groovy wraps what a reflective call throws; the wrapper says nothing about the failure. */
    private static Throwable unwrap(Throwable t) {
        while ((t instanceof InvokerInvocationException || t instanceof InvocationTargetException) && t.cause) t = t.cause
        t
    }

    /** The innermost line of the driver or of a test. */
    private static String where(Throwable t) {
        def frame = t.stackTrace.find { it.fileName ==~ /(Shelly.*|driver_tests|harness_tests)\.groovy/ }
        frame ? "${frame.fileName}:${frame.lineNumber}".toString() : ""
    }
}
