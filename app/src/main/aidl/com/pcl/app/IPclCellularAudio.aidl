package com.pcl.app;
import android.os.ParcelFileDescriptor;
interface IPclCellularAudio {
    String probe() = 1;
    ParcelFileDescriptor prepare(IBinder lease) = 2;
    boolean activate() = 3;
    boolean heartbeat() = 4;
    void stop() = 5;
    void destroy() = 16777114;
}
