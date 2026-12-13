/*
 * This file is auto-generated.  DO NOT MODIFY.
 * Using: /data/data/com.acside/files/home/android-sdk/build-tools/37.0.0/aidl -p/data/data/com.acside/files/home/android-sdk/platforms/android-37.0/framework.aidl -o/storage/emulated/0/AndroidCSProjects/tinymacro/app/build/generated/aidl_source_output_dir/debug/out -I/storage/emulated/0/AndroidCSProjects/tinymacro/app/src/main/aidl -I/storage/emulated/0/AndroidCSProjects/tinymacro/app/src/debug/aidl -I/data/data/com.acside/files/home/.gradle/caches/9.0.0/transforms/81ad18e88f2d5ad1449a8eeb102e5bf7/transformed/acslogger/aidl -d/data/data/com.acside/files/usr/tmp/aidl4989392638737713608.d /storage/emulated/0/AndroidCSProjects/tinymacro/app/src/main/aidl/com/thepp/tinymacro/shizuku/IMacroCallback.aidl
 *
 * DO NOT CHECK THIS FILE INTO A CODE TREE (e.g. git, etc..).
 * ALWAYS GENERATE THIS FILE FROM UPDATED AIDL COMPILER
 * AS A BUILD INTERMEDIATE ONLY. THIS IS NOT SOURCE CODE.
 */
package com.thepp.tinymacro.shizuku;
/** Session IDs prevent late callbacks from modifying a replacement operation. */
public interface IMacroCallback extends android.os.IInterface
{
  /** Default implementation for IMacroCallback. */
  public static class Default implements com.thepp.tinymacro.shizuku.IMacroCallback
  {
    @Override public void onOperationProgress(long sessionId, long elapsedNanos, long sampledAtNanos, long maxDurationNanos, int eventCount, boolean paused, java.lang.String detail) throws android.os.RemoteException
    {
    }
    @Override public void onPlaybackStopped(long sessionId, long elapsedNanos, java.lang.String reason, boolean isError) throws android.os.RemoteException
    {
    }
    @Override
    public android.os.IBinder asBinder() {
      return null;
    }
  }
  /** Local-side IPC implementation stub class. */
  public static abstract class Stub extends android.os.Binder implements com.thepp.tinymacro.shizuku.IMacroCallback
  {
    /** Construct the stub and attach it to the interface. */
    @SuppressWarnings("this-escape")
    public Stub()
    {
      this.attachInterface(this, DESCRIPTOR);
    }
    /**
     * Cast an IBinder object into an com.thepp.tinymacro.shizuku.IMacroCallback interface,
     * generating a proxy if needed.
     */
    public static com.thepp.tinymacro.shizuku.IMacroCallback asInterface(android.os.IBinder obj)
    {
      if ((obj==null)) {
        return null;
      }
      android.os.IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
      if (((iin!=null)&&(iin instanceof com.thepp.tinymacro.shizuku.IMacroCallback))) {
        return ((com.thepp.tinymacro.shizuku.IMacroCallback)iin);
      }
      return new com.thepp.tinymacro.shizuku.IMacroCallback.Stub.Proxy(obj);
    }
    @Override public android.os.IBinder asBinder()
    {
      return this;
    }
    @Override public boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException
    {
      if (code >= android.os.IBinder.FIRST_CALL_TRANSACTION && code <= android.os.IBinder.LAST_CALL_TRANSACTION) {
        data.enforceInterface(DESCRIPTOR);
      }
      switch (code)
      {
        case TRANSACTION_onOperationProgress:
        {
          long _arg0;
          _arg0 = data.readLong();
          long _arg1;
          _arg1 = data.readLong();
          long _arg2;
          _arg2 = data.readLong();
          long _arg3;
          _arg3 = data.readLong();
          int _arg4;
          _arg4 = data.readInt();
          boolean _arg5;
          _arg5 = (0!=data.readInt());
          java.lang.String _arg6;
          _arg6 = data.readString();
          this.onOperationProgress(_arg0, _arg1, _arg2, _arg3, _arg4, _arg5, _arg6);
          break;
        }
        case TRANSACTION_onPlaybackStopped:
        {
          long _arg0;
          _arg0 = data.readLong();
          long _arg1;
          _arg1 = data.readLong();
          java.lang.String _arg2;
          _arg2 = data.readString();
          boolean _arg3;
          _arg3 = (0!=data.readInt());
          this.onPlaybackStopped(_arg0, _arg1, _arg2, _arg3);
          break;
        }
        default:
        {
          return super.onTransact(code, data, reply, flags);
        }
      }
      return true;
    }
    private static final class Proxy implements com.thepp.tinymacro.shizuku.IMacroCallback
    {
      private android.os.IBinder mRemote;
      Proxy(android.os.IBinder remote)
      {
        mRemote = remote;
      }
      @Override public android.os.IBinder asBinder()
      {
        return mRemote;
      }
      public final java.lang.String getInterfaceDescriptor()
      {
        return DESCRIPTOR;
      }
      @Override public void onOperationProgress(long sessionId, long elapsedNanos, long sampledAtNanos, long maxDurationNanos, int eventCount, boolean paused, java.lang.String detail) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _data.writeLong(elapsedNanos);
          _data.writeLong(sampledAtNanos);
          _data.writeLong(maxDurationNanos);
          _data.writeInt(eventCount);
          _data.writeInt(((paused)?(1):(0)));
          _data.writeString(detail);
          boolean _status = mRemote.transact(Stub.TRANSACTION_onOperationProgress, _data, null, android.os.IBinder.FLAG_ONEWAY);
        }
        finally {
          _data.recycle();
        }
      }
      @Override public void onPlaybackStopped(long sessionId, long elapsedNanos, java.lang.String reason, boolean isError) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _data.writeLong(elapsedNanos);
          _data.writeString(reason);
          _data.writeInt(((isError)?(1):(0)));
          boolean _status = mRemote.transact(Stub.TRANSACTION_onPlaybackStopped, _data, null, android.os.IBinder.FLAG_ONEWAY);
        }
        finally {
          _data.recycle();
        }
      }
    }
    static final int TRANSACTION_onOperationProgress = (android.os.IBinder.FIRST_CALL_TRANSACTION + 0);
    static final int TRANSACTION_onPlaybackStopped = (android.os.IBinder.FIRST_CALL_TRANSACTION + 1);
  }
  /** @hide */
  public static final java.lang.String DESCRIPTOR = "com.thepp.tinymacro.shizuku.IMacroCallback";
  public void onOperationProgress(long sessionId, long elapsedNanos, long sampledAtNanos, long maxDurationNanos, int eventCount, boolean paused, java.lang.String detail) throws android.os.RemoteException;
  public void onPlaybackStopped(long sessionId, long elapsedNanos, java.lang.String reason, boolean isError) throws android.os.RemoteException;
}
