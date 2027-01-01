package io.utililabs.jsm.source;

import java.util.Arrays;

/** Physical UTF-16 boundaries of a decoded string. Store only changes in
 * displacement. A continuation can place the end of one character and
 * the start of its neighbour on different physical lines. */
public final class DecodedOffsets {
    private final int origin;
    private int delta,size;
    private int[] keys,values;

    public DecodedOffsets(int origin) { this.origin=delta=origin; }

    // End precedes start at the same decoded boundary. Bias unsigned keys
    // so ordinary signed binary search covers all nonnegative int indices.
    private static int key(int index,boolean start) {
        return (index<<1 ^ Integer.MIN_VALUE) | (start?1:0);
    }

    public void start(int index,int physical) { record(index,physical,true); }
    public void end(int index,int physical) { record(index,physical,false); }

    private void record(int index,int physical,boolean start) {
        int next=physical-index;
        if (delta==next) return;
        int key=key(index,start);
        if (size!=0 && keys[size-1]==key) {
            values[size-1]=delta=next;
            return;
        }
        if (size==0) {
            keys=new int[8];
            values=new int[8];
        } else if (size==keys.length) {
            int capacity=size+(size>>1);
            keys=Arrays.copyOf(keys,capacity);
            values=Arrays.copyOf(values,capacity);
        }
        keys[size]=key;
        values[size++]=delta=next;
    }

    public int start(int index) { return physical(index,true); }
    public int end(int index) { return physical(index,false); }

    // Only exact decoded boundaries are legal patch endpoints. Never round
    // through a Unicode escape, indentation gap or line continuation.
    public int index(int physical,int length,boolean start) {
        if (size==0) {
            int i=physical-origin;
            return i>=0 && i<=length?i:-1;
        }
        int low=0,high=length;
        while (low<=high) {
            int mid=(low+high)>>>1;
            int at=physical(mid,start);
            if (at<physical) low=mid+1;
            else if (at>physical) high=mid-1;
            else return mid;
        }
        return -1;
    }

    private int physical(int index,boolean start) {
        if (size==0) return origin+index;
        int key=key(index,start);
        if (key>=keys[size-1]) return delta+index;
        int at=Arrays.binarySearch(keys,0,size,key);
        if (at<0) at=-at-2;
        return index+(at<0?origin:values[at]);
    }
}
