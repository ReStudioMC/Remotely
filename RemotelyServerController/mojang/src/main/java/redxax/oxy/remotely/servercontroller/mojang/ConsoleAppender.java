package redxax.oxy.remotely.servercontroller.mojang;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;

import java.util.function.Consumer;

final class ConsoleAppender extends AbstractAppender {
    private static final PatternLayout LAYOUT = PatternLayout.newBuilder()
            .withPattern("%maxLen{[%d{HH:mm:ss}] [%t/%level]: %msg%n%throwable}{8192}")
            .withAlwaysWriteExceptions(false)
            .build();
    private final Consumer<String> output;

    private ConsoleAppender(Consumer<String> output) {
        super("RemotelyLink", null, LAYOUT, true, Property.EMPTY_ARRAY);
        this.output = output;
    }

    static AutoCloseable attach(Consumer<String> output) {
        Logger logger = (Logger) LogManager.getRootLogger();
        ConsoleAppender appender = new ConsoleAppender(output);
        appender.start();
        logger.addAppender(appender);
        return () -> {
            logger.removeAppender(appender);
            appender.stop();
        };
    }

    @Override
    public void append(LogEvent event) {
        LAYOUT.toSerializable(event).lines().limit(64).forEach(line -> output.accept(line + "\r\n"));
    }
}
