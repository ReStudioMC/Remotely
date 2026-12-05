package redxax.oxy.remotely.sunscreen.api;

public interface Presentation extends AutoCloseable {
    SunscreenFrame frame();
    TextureAtlas assets();
    void move(int x, int y);
    void button(int x, int y, int button, boolean pressed);
    void scroll(int x, int y, double amount);
    void key(int key, int modifiers, boolean pressed);
    void text(String text);
    boolean beginText();
    boolean beginRequestedText();
    default String textSeed() { return ""; }
    default void updateText(String value) { }
    boolean editing();
    boolean active();

    @Override
    void close();
}
