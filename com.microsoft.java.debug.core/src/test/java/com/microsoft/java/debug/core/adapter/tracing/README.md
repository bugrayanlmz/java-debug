# Tests of the ExplorViz tracing

These tests check that the recorded spans have the same hierarchy as the method calls of the program, also after
exceptions. They do not prove that this is true for every program. The last sections list what the tracing service
assumes and what it does not support.

Most tests start a small program from [testprograms](testprograms) in a real JVM and record it with the real tracing
service, EventHub and JDI requests. Only the exporter is different: the spans stay in memory. Each test then compares the
whole span tree, including the `ERROR` status and `explorviz.partial_end`. It also fails if the tracing service logs a
warning that the test does not expect.

## Run the tests

From the root folder of the repository, with JDK 21 or newer:

```bash
./mvnw -pl com.microsoft.java.debug.core test -Dtest='com.microsoft.java.debug.core.adapter.tracing.*Test'
```

The programs run in the same JDK as the tests. To use another one, add `-Djvm=/path/to/jdk-17/bin/java`.

VS Code does not use the JDI of the JDK, but the one of Eclipse. To run the tests with it, build the whole project once, so
that Maven downloads the Eclipse bundles, and then:

```bash
BUNDLES=~/.m2/repository/p2/osgi/bundle
unzip -o "$BUNDLES"/org.eclipse.jdt.debug/*/org.eclipse.jdt.debug-*.jar jdimodel.jar -d /tmp/eclipse-jdi
JARS=$(find "$BUNDLES" -name 'org.eclipse.core.*.jar' -o -name 'org.eclipse.debug.core-*.jar' \
    -o -name 'org.eclipse.equinox.*.jar' -o -name 'org.eclipse.osgi-*.jar' -o -name 'org.osgi.service.prefs-*.jar' | paste -sd, -)
./mvnw -pl com.microsoft.java.debug.core test -Dtest='com.microsoft.java.debug.core.adapter.tracing.*Test' \
    -Dexplorviz.test.eclipseJdi=true -Dmaven.test.additionalClasspath="/tmp/eclipse-jdi/jdimodel.jar,$JARS"
```

## Tested versions

All tests passed on macOS (arm64) in December 2026 with these versions:

| JDK | JDI |
|---|---|
| 17 (without the tests of virtual threads) | JDK 17 |
| 21.0.13 | JDK 21 |
| 23.0.2 | JDK 23 |
| 21.0.13 | Eclipse (`org.eclipse.jdt.debug` 3.25.0) |

## Scenarios

| Scenario | Expected result | Test |
|---|---|---|
| Nested and recursive calls | One span per call | `TracingIntegrationTest` |
| Exception caught by a caller | The ended calls have `ERROR`, the caller goes on | `exceptionCaughtByACaller` |
| Exception caught in the same method | No `ERROR` | `exceptionCaughtInTheSameMethod` |
| Exception in recursive calls | Only the inner calls end | `exceptionInRecursiveCalls` |
| `finally`, rethrown and replaced exceptions | Each exception is handled on its own | `finallyAndRethrownExceptions` |
| `synchronized` | The hidden catch block of the compiler changes nothing | `exceptionInSynchronizedCode` |
| Exception passes library methods | Correct parents, although the library is not recorded | `exceptionsAcrossLibraryMethods` |
| Virtual and platform threads run the same methods (Java 21) | Only the platform threads are recorded | `VirtualThreadTest` |
| Exception in a virtual thread (Java 21) | No temporary breakpoint, the recording goes on | `VirtualThreadTest` |
| Breakpoint, exception breakpoint and Step Over in a virtual thread | The user stops as usual, the recording goes on | `VirtualThreadTest` |
| Event of a thread that does not exist any more | Recorded if it was a platform thread | `platformThreadIsRecordedAfterItsEnd` (simulated events) |
| Uncaught exception | All calls end before the `UncaughtExceptionHandler` runs | `uncaughtException`, `uncaughtExceptionOfALibrary` |
| Native method replaces the exception | The recording of this thread ends | `exceptionReplacedByANativeMethod...` |
| Class initializer fails | The recording of this thread ends | `exceptionInAClassInitializer...`, `replacedExceptionOfAClassInitializer...` |
| JVM cannot load a class | The recording of this thread ends | `missingClassIsNotTakenForAnUncaughtException` |
| Catch breakpoint is not reached | The recording of this thread ends, the breakpoint is deleted | `TracingServiceTest` (simulated events) |
| Tracing service is slower than the program | Same spans as without the delay | `DelayedMethodEventsTest` |
| User and tracing breakpoint at the same place | One stop for the user, correct spans | `TracingEventIsolationTest` |
| Step Over a method that throws | The step ends at the catch block, correct spans | `TracingEventIsolationTest` |
| Exception breakpoint of the user | The program stops, the recording goes on | `ExceptionInfoDuringRecordingTest` |
| Thread is resumed while its event waits | The recording ends first (`unsafe_resume`) | `UnsafeResumeTest` |
| STOP while an event waits | No request is left, the late event changes nothing, the program goes on | `StopDuringExceptionTest` |

"The recording of this thread ends" means: its open spans get `explorviz.partial_end=true` with the reason
`exception_reconciliation_failed` and no `ERROR`. Its later events are ignored. Other threads are still recorded.

## Checked assumptions about the JVM

- The methods with an entry event but no exit event are exactly the methods on the call stack. This includes constructors,
  static initializers, lambdas, bridge methods and reflection (`StackAssumptionTest`).
- For an ordinary exception, the thread reaches the catch block that the JVM names (`CatchLocationAssumptionTest`).
- This is wrong if a native method or a class initializer replaces the exception: the JVM names a catch block that the
  thread never reaches (`CatchLocationAssumptionTest`). So the tracing service does not rely on it in these cases.
- After an uncaught exception, the JVM reports no exits for the methods of the `UncaughtExceptionHandler`. Their spans have
  the right parents, but they are partial with the reason `method_exit_missing` (`uncaughtException`).
- The JVM cannot say whether a thread was virtual if the thread was already garbage collected. This happens if the tracing
  service is far behind the program. So the tracing service remembers the platform threads from their start events, and
  asks `ThreadReference.isVirtual()` only for the others.

## Not supported

- **Virtual threads.** Their methods are not recorded on purpose, but the program can use them, and the user can debug them.
  The JVM still sends their events to the debug adapter, so they still cost time.
- **Native methods and class initializers on the call stack.** The recording of the thread ends at the exception, even if
  the program catches it normally. This is common: it happened in 8 of 18 everyday operations on JDK 21, and in 10 of 18 on
  JDK 17. Examples are a missing file, a refused connection, an interrupted `sleep()`, and on JDK 17 also reflection.
- **Span durations.** The debug adapter sets the times when it handles an event, not when the method ran. If the events pile
  up, the hierarchy is still correct, but the durations are not exact.
- **Evaluated expressions, Restart Frame, Hot Code Replace and Continue All.** They end the whole recording.

If the JVM ends at the moment when the EventHub asks it something, the JDI of the JDK sometimes waits forever. This also
happens without a recording. So a test must not wait for the end of the EventHub after it has stopped the recording.
