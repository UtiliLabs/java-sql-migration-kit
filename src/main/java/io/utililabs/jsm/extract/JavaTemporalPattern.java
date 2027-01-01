package io.utililabs.jsm.extract;

import java.util.*;
import io.utililabs.jsm.sql.TemporalFormat.YearBasis;

/** Redacted field descriptions at the Java producer. The original Java mask is never treated as a DB mask. */
final class JavaTemporalPattern {
    static MapperSymbol.Input standard(String name) {
        // ISO predefined formatters have variable widths and optional fields.
        // Do not present a fabricated fixed-width user pattern as evidence.
        String fields;
        switch (name) {
            case "BASIC_ISO_DATE": fields="PROLEPTIC_YEAR(4),MONTH(2),DAY_OF_MONTH(2),OPTIONAL_OFFSET"; break;
            case "ISO_LOCAL_DATE": fields="PROLEPTIC_YEAR,MONTH(2),DAY_OF_MONTH(2)"; break;
            case "ISO_LOCAL_TIME": fields="HOUR_24(2),MINUTE(2),OPTIONAL_SECOND,OPTIONAL_FRACTION"; break;
            case "ISO_LOCAL_DATE_TIME":
                fields="PROLEPTIC_YEAR,MONTH(2),DAY_OF_MONTH(2),HOUR_24(2),MINUTE(2),OPTIONAL_SECOND,OPTIONAL_FRACTION";
                break;
            case "ISO_ORDINAL_DATE": fields="PROLEPTIC_YEAR,DAY_OF_YEAR(3),OPTIONAL_OFFSET"; break;
            case "ISO_WEEK_DATE": fields="WEEK_YEAR,WEEK_OF_YEAR(2),DAY_OF_WEEK,OPTIONAL_OFFSET"; break;
            default: return null;
        }
        return new MapperSymbol.Input("DATE_TIME_FORMATTER["+fields+"]",
                YearBasis.fields(!name.equals("ISO_LOCAL_TIME") && !name.equals("ISO_WEEK_DATE"),name.equals("ISO_WEEK_DATE")));
    }

    /** LocalDate/Time parsing only. Keep literal text out of the field model.
     * Pattern construction and the value round trip still validate field widths. */
    static boolean numericCivil(String pattern) {
        if (pattern==null || pattern.isEmpty() || pattern.length()>64) return false;
        boolean quoted=false,field=false;
        for (int i=0;i<pattern.length();) {
            char c=pattern.charAt(i++);
            if (c=='\'') {
                if (i<pattern.length() && pattern.charAt(i)=='\'') i++;
                else quoted=!quoted;
                continue;
            }
            if (quoted) continue;
            if ("[]{}#".indexOf(c)>=0 || Character.isISOControl(c)) return false;
            if (!(c>='A' && c<='Z' || c>='a' && c<='z')) continue;
            if ("uyMLdDHmsSnNA".indexOf(c)<0) return false;
            int first=i-1;
            while (i<pattern.length() && pattern.charAt(i)==c) i++;
            if ((c=='M' || c=='L') && i-first>2) return false;
            field=true;
        }
        return field && !quoted;
    }

    static MapperSymbol.Input fields(String pattern,boolean modern) {
        String formatter=modern?"DATE_TIME_FORMATTER":"SIMPLE_DATE_FORMAT";
        if (pattern==null || pattern.length()>256) return new MapperSymbol.Input(formatter+"(PATTERN_REVIEW)");
        List<String> fields=new ArrayList<>();
        boolean quoted=false;
        boolean calendar=false,week=false;
        for (int i=0;i<pattern.length();) {
            char c=pattern.charAt(i++);
            if (c=='\'') {
                if (i<pattern.length() && pattern.charAt(i)=='\'') i++;
                else quoted=!quoted;
                continue;
            }
            if (quoted || !(c>='A' && c<='Z' || c>='a' && c<='z')) continue;
            int begin=i-1;
            while (i<pattern.length() && pattern.charAt(i)==c) i++;
            String name;
            switch (c) {
                case 'y': name=modern?"YEAR_OF_ERA":"YEAR"; break;
                case 'Y': name="WEEK_YEAR"; break;
                case 'u': name=modern?"PROLEPTIC_YEAR":"DAY_OF_WEEK"; break;
                case 'M': name="MONTH"; break;
                case 'd': name="DAY_OF_MONTH"; break;
                case 'D': name="DAY_OF_YEAR"; break;
                case 'H': name="HOUR_24"; break;
                case 'k': name="CLOCK_HOUR_24"; break;
                case 'K': name="HOUR_AM_PM"; break;
                case 'h': name="CLOCK_HOUR_12"; break;
                case 'a': name="AM_PM"; break;
                case 'w': name="WEEK_OF_YEAR"; break;
                case 'W': name="WEEK_OF_MONTH"; break;
                case 'E': name="DAY_OF_WEEK_TEXT"; break;
                case 'L': name="STANDALONE_MONTH"; break;
                case 'G': name="ERA"; break;
                case 'X': case 'Z': name="ZONE_OFFSET"; break;
                case 'z': name="ZONE_NAME"; break;
                case 'x': case 'O': name=modern?"ZONE_OFFSET":"OTHER_FIELD"; break;
                case 'V': name=modern?"ZONE_ID":"OTHER_FIELD"; break;
                case 'n': name=modern?"NANO_OF_SECOND":"OTHER_FIELD"; break;
                case 'N': name=modern?"NANO_OF_DAY":"OTHER_FIELD"; break;
                case 'A': name=modern?"MILLI_OF_DAY":"OTHER_FIELD"; break;
                case 'm': name="MINUTE"; break;
                case 's': name="SECOND"; break;
                case 'S': name=modern?"FRACTION":"MILLISECOND"; break;
                default: name="OTHER_FIELD";
            }
            fields.add(name+"("+ (i-begin) +")");
            calendar|=c=='y' || c=='u' && modern;
            week|=c=='Y';
        }
        if (quoted) return new MapperSymbol.Input(formatter+"(PATTERN_REVIEW)");
        return new MapperSymbol.Input(formatter+"["+String.join(",",fields)+"]",YearBasis.fields(calendar,week));
    }
}
