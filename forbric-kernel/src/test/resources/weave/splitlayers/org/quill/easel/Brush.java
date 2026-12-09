package org.quill.easel;

public class Brush {
	public static void sketch(String g) { Canvas.LOG.add("sketch:" + g); }
	public static void light(String g) { Canvas.LOG.add("light:" + g); }
	public static void dark(String g) { Canvas.LOG.add("dark:" + g); }
	public static void letter(String g, int width) { Canvas.LOG.add("letter:" + g); }
	public static void sign(String d) { Canvas.LOG.add("sign:" + d); }
}
