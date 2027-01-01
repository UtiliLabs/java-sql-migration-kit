package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.math.BigInteger;

/** Shared integral interval operations after Java promotion or SQL width checks. */
public enum BitInterval {
    AND, OR, XOR;

    NumericRange range(NumericRange left,NumericRange right) {
        BigInteger lo=left.min.toBigIntegerExact(),hi=left.max.toBigIntegerExact();
        BigInteger low=right.min.toBigIntegerExact(),high=right.max.toBigIntegerExact();
        int sign=width(lo,hi,low,high);
        return new NumericRange(new BigDecimal(bound(lo,hi,low,high,sign,false)),
                new BigDecimal(bound(lo,hi,low,high,sign,true)),0);
    }

    public long[] signed(long first,long last,long otherFirst,long otherLast) {
        if (first>last || otherFirst>otherLast) throw new IllegalArgumentException("Invalid operand range");
        BigInteger lo=BigInteger.valueOf(first),hi=BigInteger.valueOf(last);
        BigInteger low=BigInteger.valueOf(otherFirst),high=BigInteger.valueOf(otherLast);
        int sign=width(lo,hi,low,high);
        return new long[]{bound(lo,hi,low,high,sign,false).longValueExact(),
                bound(lo,hi,low,high,sign,true).longValueExact()};
    }

    private static int width(BigInteger lo,BigInteger hi,BigInteger low,BigInteger high) {
        return Math.max(Math.max(lo.bitLength(),hi.bitLength()),Math.max(low.bitLength(),high.bitLength()));
    }

    // Optimize the output prefix while retaining all feasible operand prefixes.
    // Four tightness flags encode equality to each lower/upper bound. Flipping
    // only the leading sign bit gives signed order, including unsigned BIGINT
    // domains represented by an additional zero sign bit.
    private BigInteger bound(BigInteger lo,BigInteger hi,BigInteger low,BigInteger high,
                             int sign,boolean maximum) {
        int states=1<<15;
        BigInteger result=BigInteger.ZERO;
        for (int i=sign;i>=0;i--) {
            int flip=i==sign?1:0;
            int a=(lo.testBit(i)?1:0)^flip,b=(hi.testBit(i)?1:0)^flip;
            int c=(low.testBit(i)?1:0)^flip,d=(high.testBit(i)?1:0)^flip;
            int zero=0,one=0;
            for (int pending=states;pending!=0;pending&=pending-1) {
                int flags=Integer.numberOfTrailingZeros(pending);
                for (int x=(flags&1)==0?0:a;x<=((flags&2)==0?1:b);x++) {
                    for (int y=(flags&4)==0?0:c;y<=((flags&8)==0?1:d);y++) {
                        int next=flags&((x==a?1:0)|(x==b?2:0)|(y==c?4:0)|(y==d?8:0));
                        int u=x^flip,v=y^flip;
                        int bit=this==AND?u&v:this==OR?u|v:u^v;
                        if (bit==0) zero|=1<<next;
                        else one|=1<<next;
                    }
                }
            }
            boolean takeOne=zero==0 || one!=0 && maximum!=(i==sign);
            states=takeOne?one:zero;
            if (takeOne) result=i==sign?BigInteger.ONE.shiftLeft(i).negate():result.setBit(i);
        }
        return result;
    }
}
