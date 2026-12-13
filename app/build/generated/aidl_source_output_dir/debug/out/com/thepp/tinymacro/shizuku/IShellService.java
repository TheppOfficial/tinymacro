/*
 * This file is auto-generated.  DO NOT MODIFY.
 * Using: /data/data/com.acside/files/home/android-sdk/build-tools/37.0.0/aidl -p/data/data/com.acside/files/home/android-sdk/platforms/android-37.0/framework.aidl -o/storage/emulated/0/AndroidCSProjects/tinymacro/app/build/generated/aidl_source_output_dir/debug/out -I/storage/emulated/0/AndroidCSProjects/tinymacro/app/src/main/aidl -I/storage/emulated/0/AndroidCSProjects/tinymacro/app/src/debug/aidl -I/data/data/com.acside/files/home/.gradle/caches/9.0.0/transforms/81ad18e88f2d5ad1449a8eeb102e5bf7/transformed/acslogger/aidl -d/data/data/com.acside/files/usr/tmp/aidl462069773698076988.d /storage/emulated/0/AndroidCSProjects/tinymacro/app/src/main/aidl/com/thepp/tinymacro/shizuku/IShellService.aidl
 *
 * DO NOT CHECK THIS FILE INTO A CODE TREE (e.g. git, etc..).
 * ALWAYS GENERATE THIS FILE FROM UPDATED AIDL COMPILER
 * AS A BUILD INTERMEDIATE ONLY. THIS IS NOT SOURCE CODE.
 */
package com.thepp.tinymacro.shizuku;
/** Small control messages only. Capture and complete scripts travel through file descriptors. */
public interface IShellService extends android.os.IInterface
{
  /** Default implementation for IShellService. */
  public static class Default implements com.thepp.tinymacro.shizuku.IShellService
  {
    @Override public boolean startCapture(long sessionId, android.os.ParcelFileDescriptor output, com.thepp.tinymacro.shizuku.IMacroCallback callback, int left, int top, int right, int bottom) throws android.os.RemoteException
    {
      return false;
    }
    @Override public void stopCapture(long sessionId, long stopTimeNanos) throws android.os.RemoteException
    {
    }
    @Override public boolean play(long sessionId, android.os.ParcelFileDescriptor script, int loopMode, int loopCount, long timerMs, com.thepp.tinymacro.shizuku.IMacroCallback callback) throws android.os.RemoteException
    {
      return false;
    }
    @Override public void stopPlayback(long sessionId) throws android.os.RemoteException
    {
    }
    @Override public void setPaused(long sessionId, boolean paused, long atNanos) throws android.os.RemoteException
    {
    }
    @Override public void updateOverlayBounds(int left, int top, int right, int bottom) throws android.os.RemoteException
    {
    }
    @Override public void controlTouchStarted(long sessionId, long eventTimeMs) throws android.os.RemoteException
    {
    }
    @Override public java.lang.String capabilities() throws android.os.RemoteException
    {
      return null;
    }
    // Reserved Shizuku user-service destroy transaction, do not renumber.
    @Override public void destroy() throws android.os.RemoteException
    {
    }
    @Override
    public android.os.IBinder asBinder() {
      return null;
    }
  }
  /** Local-side IPC implementation stub class. */
  public static abstract class Stub extends android.os.Binder implements com.thepp.tinymacro.shizuku.IShellService
  {
    /** Construct the stub and attach it to the interface. */
    @SuppressWarnings("this-escape")
    public Stub()
    {
      this.attachInterface(this, DESCRIPTOR);
    }
    /**
     * Cast an IBinder object into an com.thepp.tinymacro.shizuku.IShellService interface,
     * generating a proxy if needed.
     */
    public static com.thepp.tinymacro.shizuku.IShellService asInterface(android.os.IBinder obj)
    {
      if ((obj==null)) {
        return null;
      }
      android.os.IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
      if (((iin!=null)&&(iin instanceof com.thepp.tinymacro.shizuku.IShellService))) {
        return ((com.thepp.tinymacro.shizuku.IShellService)iin);
      }
      return new com.thepp.tinymacro.shizuku.IShellService.Stub.Proxy(obj);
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
        case TRANSACTION_startCapture:
        {
          long _arg0;
          _arg0 = data.readLong();
          android.os.ParcelFileDescriptor _arg1;
          _arg1 = _Parcel.readTypedObject(data, android.os.ParcelFileDescriptor.CREATOR);
          com.thepp.tinymacro.shizuku.IMacroCallback _arg2;
          _arg2 = com.thepp.tinymacro.shizuku.IMacroCallback.Stub.asInterface(data.readStrongBinder());
          int _arg3;
          _arg3 = data.readInt();
          int _arg4;
          _arg4 = data.readInt();
          int _arg5;
          _arg5 = data.readInt();
          int _arg6;
          _arg6 = data.readInt();
          boolean _result = this.startCapture(_arg0, _arg1, _arg2, _arg3, _arg4, _arg5, _arg6);
          reply.writeNoException();
          reply.writeInt(((_result)?(1):(0)));
          break;
        }
        case TRANSACTION_stopCapture:
        {
          long _arg0;
          _arg0 = data.readLong();
          long _arg1;
          _arg1 = data.readLong();
          this.stopCapture(_arg0, _arg1);
          reply.writeNoException();
          break;
        }
        case TRANSACTION_play:
        {
          long _arg0;
          _arg0 = data.readLong();
          android.os.ParcelFileDescriptor _arg1;
          _arg1 = _Parcel.readTypedObject(data, android.os.ParcelFileDescriptor.CREATOR);
          int _arg2;
          _arg2 = data.readInt();
          int _arg3;
          _arg3 = data.readInt();
          long _arg4;
          _arg4 = data.readLong();
          com.thepp.tinymacro.shizuku.IMacroCallback _arg5;
          _arg5 = com.thepp.tinymacro.shizuku.IMacroCallback.Stub.asInterface(data.readStrongBinder());
          boolean _result = this.play(_arg0, _arg1, _arg2, _arg3, _arg4, _arg5);
          reply.writeNoException();
          reply.writeInt(((_result)?(1):(0)));
          break;
        }
        case TRANSACTION_stopPlayback:
        {
          long _arg0;
          _arg0 = data.readLong();
          this.stopPlayback(_arg0);
          reply.writeNoException();
          break;
        }
        case TRANSACTION_setPaused:
        {
          long _arg0;
          _arg0 = data.readLong();
          boolean _arg1;
          _arg1 = (0!=data.readInt());
          long _arg2;
          _arg2 = data.readLong();
          this.setPaused(_arg0, _arg1, _arg2);
          reply.writeNoException();
          break;
        }
        case TRANSACTION_updateOverlayBounds:
        {
          int _arg0;
          _arg0 = data.readInt();
          int _arg1;
          _arg1 = data.readInt();
          int _arg2;
          _arg2 = data.readInt();
          int _arg3;
          _arg3 = data.readInt();
          this.updateOverlayBounds(_arg0, _arg1, _arg2, _arg3);
          reply.writeNoException();
          break;
        }
        case TRANSACTION_controlTouchStarted:
        {
          long _arg0;
          _arg0 = data.readLong();
          long _arg1;
          _arg1 = data.readLong();
          this.controlTouchStarted(_arg0, _arg1);
          reply.writeNoException();
          break;
        }
        case TRANSACTION_capabilities:
        {
          java.lang.String _result = this.capabilities();
          reply.writeNoException();
          reply.writeString(_result);
          break;
        }
        case TRANSACTION_destroy:
        {
          this.destroy();
          reply.writeNoException();
          break;
        }
        default:
        {
          return super.onTransact(code, data, reply, flags);
        }
      }
      return true;
    }
    private static final class Proxy implements com.thepp.tinymacro.shizuku.IShellService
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
      @Override public boolean startCapture(long sessionId, android.os.ParcelFileDescriptor output, com.thepp.tinymacro.shizuku.IMacroCallback callback, int left, int top, int right, int bottom) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        boolean _result;
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _Parcel.writeTypedObject(_data, output, 0);
          _data.writeStrongInterface(callback);
          _data.writeInt(left);
          _data.writeInt(top);
          _data.writeInt(right);
          _data.writeInt(bottom);
          boolean _status = mRemote.transact(Stub.TRANSACTION_startCapture, _data, _reply, 0);
          _reply.readException();
          _result = (0!=_reply.readInt());
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
        return _result;
      }
      @Override public void stopCapture(long sessionId, long stopTimeNanos) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _data.writeLong(stopTimeNanos);
          boolean _status = mRemote.transact(Stub.TRANSACTION_stopCapture, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
      @Override public boolean play(long sessionId, android.os.ParcelFileDescriptor script, int loopMode, int loopCount, long timerMs, com.thepp.tinymacro.shizuku.IMacroCallback callback) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        boolean _result;
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _Parcel.writeTypedObject(_data, script, 0);
          _data.writeInt(loopMode);
          _data.writeInt(loopCount);
          _data.writeLong(timerMs);
          _data.writeStrongInterface(callback);
          boolean _status = mRemote.transact(Stub.TRANSACTION_play, _data, _reply, 0);
          _reply.readException();
          _result = (0!=_reply.readInt());
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
        return _result;
      }
      @Override public void stopPlayback(long sessionId) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          boolean _status = mRemote.transact(Stub.TRANSACTION_stopPlayback, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
      @Override public void setPaused(long sessionId, boolean paused, long atNanos) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _data.writeInt(((paused)?(1):(0)));
          _data.writeLong(atNanos);
          boolean _status = mRemote.transact(Stub.TRANSACTION_setPaused, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
      @Override public void updateOverlayBounds(int left, int top, int right, int bottom) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeInt(left);
          _data.writeInt(top);
          _data.writeInt(right);
          _data.writeInt(bottom);
          boolean _status = mRemote.transact(Stub.TRANSACTION_updateOverlayBounds, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
      @Override public void controlTouchStarted(long sessionId, long eventTimeMs) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _data.writeLong(sessionId);
          _data.writeLong(eventTimeMs);
          boolean _status = mRemote.transact(Stub.TRANSACTION_controlTouchStarted, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
      @Override public java.lang.String capabilities() throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        java.lang.String _result;
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          boolean _status = mRemote.transact(Stub.TRANSACTION_capabilities, _data, _reply, 0);
          _reply.readException();
          _result = _reply.readString();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
        return _result;
      }
      // Reserved Shizuku user-service destroy transaction, do not renumber.
      @Override public void destroy() throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          boolean _status = mRemote.transact(Stub.TRANSACTION_destroy, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
    }
    static final int TRANSACTION_startCapture = (android.os.IBinder.FIRST_CALL_TRANSACTION + 0);
    static final int TRANSACTION_stopCapture = (android.os.IBinder.FIRST_CALL_TRANSACTION + 1);
    static final int TRANSACTION_play = (android.os.IBinder.FIRST_CALL_TRANSACTION + 2);
    static final int TRANSACTION_stopPlayback = (android.os.IBinder.FIRST_CALL_TRANSACTION + 3);
    static final int TRANSACTION_setPaused = (android.os.IBinder.FIRST_CALL_TRANSACTION + 4);
    static final int TRANSACTION_updateOverlayBounds = (android.os.IBinder.FIRST_CALL_TRANSACTION + 5);
    static final int TRANSACTION_controlTouchStarted = (android.os.IBinder.FIRST_CALL_TRANSACTION + 6);
    static final int TRANSACTION_capabilities = (android.os.IBinder.FIRST_CALL_TRANSACTION + 7);
    static final int TRANSACTION_destroy = (android.os.IBinder.FIRST_CALL_TRANSACTION + 16777114);
  }
  /** @hide */
  public static final java.lang.String DESCRIPTOR = "com.thepp.tinymacro.shizuku.IShellService";
  public boolean startCapture(long sessionId, android.os.ParcelFileDescriptor output, com.thepp.tinymacro.shizuku.IMacroCallback callback, int left, int top, int right, int bottom) throws android.os.RemoteException;
  public void stopCapture(long sessionId, long stopTimeNanos) throws android.os.RemoteException;
  public boolean play(long sessionId, android.os.ParcelFileDescriptor script, int loopMode, int loopCount, long timerMs, com.thepp.tinymacro.shizuku.IMacroCallback callback) throws android.os.RemoteException;
  public void stopPlayback(long sessionId) throws android.os.RemoteException;
  public void setPaused(long sessionId, boolean paused, long atNanos) throws android.os.RemoteException;
  public void updateOverlayBounds(int left, int top, int right, int bottom) throws android.os.RemoteException;
  public void controlTouchStarted(long sessionId, long eventTimeMs) throws android.os.RemoteException;
  public java.lang.String capabilities() throws android.os.RemoteException;
  // Reserved Shizuku user-service destroy transaction, do not renumber.
  public void destroy() throws android.os.RemoteException;
  /** @hide */
  static class _Parcel {
    static private <T> T readTypedObject(
        android.os.Parcel parcel,
        android.os.Parcelable.Creator<T> c) {
      if (parcel.readInt() != 0) {
          return c.createFromParcel(parcel);
      } else {
          return null;
      }
    }
    static private <T extends android.os.Parcelable> void writeTypedObject(
        android.os.Parcel parcel, T value, int parcelableFlags) {
      if (value != null) {
        parcel.writeInt(1);
        value.writeToParcel(parcel, parcelableFlags);
      } else {
        parcel.writeInt(0);
      }
    }
  }
}
