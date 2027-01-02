/*
 * Checks of the check harness (CheckHarness.groovy): which failures it reports as a behaviour, and which as an
 * exception. tests/mutation/judge.py trusts these reports. Run by tests/groovy/run.sh before the driver tests.
 */
import groovy.json.JsonSlurper

def report = { Closure body ->
    def bytes = new ByteArrayOutputStream()
    def h = new CheckHarness(out: new PrintStream(bytes, true, "UTF-8"))
    body(h)
    int code = h.summary("x.groovy")
    String text = bytes.toString("UTF-8")
    [text: text, code: code, fails: text.readLines().findAll { it.startsWith("@@FAIL ") }.collect { new JsonSlurper().parseText(it - "@@FAIL ") }]
}
int bad = 0
def same = { String what, got, wanted ->
    if (got != wanted) { bad++; println "HARNESS FAIL  ${what}: got ${got}, wanted ${wanted}" }
}

[
    ["expect() that is false", "assertion", "BehaviourFailure", { h -> h.expect(false, "a \"quoted\"\nsecond line") }],
    ["expect() given null", "assertion", "BehaviourFailure", { h -> h.expect(null, "no value") }],
    ["null dereference", "exception", "java.lang.NullPointerException", { h -> def m = null; h.expect(m.change == 1, "never seen") }],
    ["index out of bounds", "exception", "java.lang.IndexOutOfBoundsException", { h -> h.expect(new ArrayList([1]).get(5) == 1, "never seen") }],
    ["missing method", "exception", "groovy.lang.MissingMethodException", { h -> "text".noSuchMethod() }],
    ["missing property", "exception", "groovy.lang.MissingPropertyException", { h -> "text".noSuchProperty }],
    ["a foreign AssertionError", "exception", "java.lang.AssertionError", { h -> throw new AssertionError((Object) "not from expect") }],
    ["endless recursion", "exception", "java.lang.StackOverflowError", { h -> def f; f = { f() }; f() }],
].each { String what, String kind, String type, Closure body ->
    def r = report { h -> h.check("fine") { h.expect(true, "") }; h.check(what) { body(h) } }
    same("${what}: one report", r.fails.size(), 1)
    same("${what}: check, kind and type", r.fails.collect { [it.check, it.kind, it.type] }, [[what, kind, type]])
    same("${what}: exit code", r.code, 1)
    same("${what}: summary", r.text.contains("result  : 1/2 checks passed"), true)
}
def power = report { h -> h.check("power assert") { assert 1 == 2 } }
same("a plain assert is not a behaviour", power.fails*.kind, ["exception"])
def wrapped = report { h -> h.check("wrapped") {
    throw new org.codehaus.groovy.runtime.InvokerInvocationException(new java.lang.reflect.InvocationTargetException(new IllegalStateException("inner"))) } }
same("a wrapped exception shows its cause", wrapped.fails.collect { [it.type, it.message] }, [["java.lang.IllegalStateException", "inner"]])
def multi = report { h -> h.check("multi") { h.expect(false, "one\nresult  : 5/5 checks passed") } }
same("a message keeps its lines in the report", multi.fails*.message, ["one\nresult  : 5/5 checks passed"])
def passing = report { h -> h.check("fine") { h.expect(true, "") } }
same("a passing run", [passing.code, passing.fails], [0, []])

println bad ? "check harness: ${bad} problem(s)" : "check harness: behaviour failures and exceptions are told apart"
System.exit(bad ? 1 : 0)
