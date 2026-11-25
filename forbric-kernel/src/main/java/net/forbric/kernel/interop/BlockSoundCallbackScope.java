/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.interop;
import java.util.ArrayList;import java.util.Arrays;import java.util.List;import java.util.function.Function;import java.util.function.Supplier;

/**
 * The native block still plays its sound; the guest callbacks open around that playback supply the original sound-group
 * override only when queried, and the original playback only when the block plays.
 *
 * <p>A query frame's callback takes {@code [state, pos, original]}; {@code original} is a {@link CallbackFrames.Next}:
 * applied to the state the handler passes on, it is the next frame inward, or the native query for that state.
 *
 * <p>A playback frame is opened for one entity — the one the wrapped native playback was handed — and its callback takes
 * {@code [entity, sound, volume, pitch, original]}; {@code original}, applied to the arguments the handler passes on, is
 * the next frame inward, or the native {@code entity.playSound}. A block that plays for another entity (its own override,
 * a passenger) plays through no frame opened for this one.
 */
public final class BlockSoundCallbackScope {
	private static final CallbackFrames<Function<Object[],Object>> FRAMES=new CallbackFrames<>();
	private record Playback(Object entity,Function<Object[],Object> callback){}
	private static final CallbackFrames<Playback> PLAYBACK=new CallbackFrames<>();
	private BlockSoundCallbackScope() { }
	public static Object enter(Function<Object[],Object> callback){return FRAMES.enter(callback);}
	public static void leave(Object previous){FRAMES.leave(previous);}
	/**
	 * The innermost frame alone, handed {@code nativeQuery} itself: the single-frame contract this scope first had. The
	 * native sound methods do not read it; they ask {@link #compose}, which runs every open frame.
	 */
	public static Object query(Object state,Object pos,Supplier<?> nativeQuery){var callback=FRAMES.innermost();return callback==null?nativeQuery.get():callback.apply(new Object[]{state,pos,nativeQuery});}
	/**
	 * Every open frame, outermost first, each handed the next one inward as its original; the innermost is handed
	 * {@code nativeQuery}, which answers for whatever state the handlers pass on.
	 */
	public static Object compose(Object state,Object pos,Function<Object,Object> nativeQuery){
		List<Function<Object[],Object>> frames=FRAMES.outermostFirst();if(frames.isEmpty())return nativeQuery.apply(state);
		Object open=FRAMES.suspend();
		try{return call(frames,0,state,pos,nativeQuery);}finally{FRAMES.leave(open);}
	}
	private static Object call(List<Function<Object[],Object>> frames,int index,Object state,Object pos,Function<Object,Object> nativeQuery){
		if(index==frames.size())return nativeQuery.apply(state);
		return frames.get(index).apply(new Object[]{state,pos,new CallbackFrames.Next(state,passed->call(frames,index+1,passed,pos,nativeQuery))});
	}

	/** Opens a playback frame for {@code entity} inside the current ones; returns what {@link #leavePlayback} restores. */
	public static Object enterPlayback(Object entity,Function<Object[],Object> callback){return PLAYBACK.enter(new Playback(entity,callback));}
	public static void leavePlayback(Object previous){PLAYBACK.leave(previous);}
	/** Whether a playback frame is open for {@code entity}: without one, the native playback is all there is. */
	public static boolean playing(Object entity){for(Playback frame:PLAYBACK.outermostFirst())if(frame.entity()==entity)return true;return false;}
	/**
	 * Every playback frame open for the entity {@code args[0]} ({@code [entity, sound, volume, pitch]}), outermost first,
	 * each handed the next one inward as its original; the innermost is handed {@code nativePlay}, which plays whatever the
	 * handlers pass on. While they run the thread has no playback frame open: a sound the handlers themselves cause is
	 * another call, which vanilla's wrap of this one never reached.
	 */
	public static Object play(Object[] args,Function<Object[],Object> nativePlay){
		List<Function<Object[],Object>> frames=new ArrayList<>();for(Playback frame:PLAYBACK.outermostFirst())if(frame.entity()==args[0])frames.add(frame.callback());
		if(frames.isEmpty())return nativePlay.apply(args);
		Object open=PLAYBACK.suspend();
		try{return played(frames,0,args,nativePlay);}finally{PLAYBACK.leave(open);}
	}
	private static Object played(List<Function<Object[],Object>> frames,int index,Object[] args,Function<Object[],Object> nativePlay){
		if(index==frames.size())return nativePlay.apply(args);
		Object[] handed=Arrays.copyOf(args,args.length+1);handed[args.length]=(Function<Object[],Object>)passed->played(frames,index+1,passed,nativePlay);
		return frames.get(index).apply(handed);
	}
}
