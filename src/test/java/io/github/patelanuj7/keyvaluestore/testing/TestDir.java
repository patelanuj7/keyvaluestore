package io.github.patelanuj7.keyvaluestore.testing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Injects a fresh, empty temporary directory into a {@code Path} field before each test and deletes
 * it afterwards. Used instead of JUnit's {@code @TempDir}, whose cleanup fails the test on Windows
 * when an antivirus scanner or indexer briefly holds a file the test just closed. See {@link
 * TestDirExtension}.
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(TestDirExtension.class)
public @interface TestDir {}
