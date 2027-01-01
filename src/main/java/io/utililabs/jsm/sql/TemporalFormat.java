package io.utililabs.jsm.sql;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.temporal.IsoFields;
import java.util.*;

/** A display format, not a timestamp value. An absent field contributes no characters. */
public final class TemporalFormat {
    public enum YearBasis { UNKNOWN, CALENDAR, WEEK, MIXED;
        public static YearBasis fields(boolean calendar,boolean week) {
            if (calendar && week) return MIXED;
            return calendar?CALENDAR:week?WEEK:UNKNOWN;
        }
    }
    enum Field { YEAR, MONTH, DAY, HOUR24, MINUTE, SECOND, FRACTION, ISO_YEAR, ISO_WEEK, WEEKDAY_SUNDAY_ZERO,
        WEEKDAY_SUNDAY_ONE, WEEKDAY_MONDAY_ONE, WEEKDAY_SESSION, ZONE_HOUR, ZONE_MINUTE, LITERAL, HOUR12, MERIDIEM }

    static final class Part {
        final Field field;
        final int digits;
        final String literal;
        Part(Field field, int digits, String literal) {
            this.field = field;
            this.digits = digits;
            this.literal = literal;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Part)) return false;
            Part p=(Part)other;
            return field==p.field && digits==p.digits && literal.equals(p.literal);
        }
        @Override public int hashCode() { return Objects.hash(field,digits,literal); }
    }

    private static final String[] MODELS = {"YYYY", "HH24", "MM", "DD", "MI", "SS","IYYY","IW","TZH","TZM"};
    private static final Field[] POSITION_FIELDS=Field.values();
    private static final Field[] FIELDS = {Field.YEAR, Field.HOUR24, Field.MONTH, Field.DAY, Field.MINUTE, Field.SECOND,
            Field.ISO_YEAR,Field.ISO_WEEK,Field.ZONE_HOUR,Field.ZONE_MINUTE};
    private static final String MYSQL_CODES = "YHmdis";
    private final List<Part> parts;

    private TemporalFormat(List<Part> parts) { this.parts = Collections.unmodifiableList(parts); }

    @Override public boolean equals(Object other) { return other instanceof TemporalFormat && parts.equals(((TemporalFormat)other).parts); }
    @Override public int hashCode() { return parts.hashCode(); }

    static TemporalFormat parseChoices(List<String> masks,Dialect dialect,int limit,int offset) throws SqlProblem {
        return parseChoices(masks,dialect,limit,offset,null);
    }

    static TemporalFormat parseChoices(List<String> masks,Dialect dialect,int limit,int offset,Integer precision) throws SqlProblem {
        if (masks==null || masks.isEmpty()) throw new SqlProblem("FORMAT_BIND_VALUE_REQUIRED",offset);
        TemporalFormat uniform=null;
        int index=0;
        for (Object item:masks) {
            if ((index++&15)==0) SqlSyntax.checkpoint(offset);
            if (!(item instanceof String)) throw new SqlProblem("FORMAT_BIND_VALUE_REQUIRED",offset);
            String mask=(String)item;
            if (mask.isEmpty() || mask.length()>limit || mask.indexOf('\\')>=0 || mask.indexOf('\'')>=0)
                throw new SqlProblem("FORMAT_BIND_VALUE_REQUIRED",offset);
            TemporalFormat parsed=parse(mask,dialect,offset,precision);
            if (uniform!=null && !uniform.equals(parsed))
                throw new SqlProblem("FORMAT_BIND_BRANCH_CONTRACT_REQUIRED",offset);
            uniform=parsed;
        }
        if (uniform==null) throw new SqlProblem("FORMAT_BIND_VALUE_REQUIRED",offset);
        return uniform;
    }

    /** Numeric civil timestamp fields shared by the two template syntaxes; no locale or zone substitution. */
    String nativeTimestampMask(Dialect db,int offset) throws SqlProblem {
        return nativeTimestampMask(db,null,null,null,offset);
    }

    String nativeTimestampMask(Dialect db,LocalDateTime civil,DayOfWeek sourceWeekStart,DayOfWeek targetWeekStart,int offset) throws SqlProblem {
        if (db!=Dialect.POSTGRESQL && !db.has(Dialect.Feature.PERCENT_DATE_FORMAT) && !(db.has(Dialect.Feature.TERRITORY_WEEKDAY) && targetWeekStart!=null))
            throw new SqlProblem("FORMAT_TARGET_FUNCTION_REQUIRED",offset);
        StringBuilder mask=new StringBuilder();
        for (Part part:parts) {
            if (part.field==Field.LITERAL) {
                literal(mask,part.literal,db,offset);
            } else if (part.field==Field.HOUR12) {
                if (db==Dialect.TIBERO) throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",offset);
                mask.append(db.has(Dialect.Feature.PERCENT_DATE_FORMAT)?"%h":"HH12");
            } else if (part.field==Field.MERIDIEM) {
                if (db==Dialect.POSTGRESQL) mask.append(part.literal);
                else if (db==Dialect.MYSQL && part.literal.equals("AM")) mask.append("%p");
                else throw new SqlProblem("FORMAT_MERIDIEM_PROFILE_REQUIRED",offset);
            } else if (part.field==Field.FRACTION) {
                if (db.has(Dialect.Feature.FF_FRACTION)) mask.append("FF").append(part.digits);
                else if (db==Dialect.POSTGRESQL && part.digits>=1 && part.digits<=6)
                    mask.append(part.digits==6?"US":part.digits==3?"MS":"FF"+part.digits);
                else if (db.has(Dialect.Feature.PERCENT_DATE_FORMAT) && part.digits==6) mask.append("%f");
                else throw new SqlProblem("FORMAT_PRECISION_LOSS",offset);
            } else if (part.field==Field.ISO_YEAR || part.field==Field.ISO_WEEK) {
                if (db==Dialect.TIBERO && part.field==Field.ISO_WEEK)
                    throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",offset);
                if (part.field==Field.ISO_YEAR) mask.append(db.has(Dialect.Feature.PERCENT_DATE_FORMAT)?"%x":"IYYY");
                else mask.append(db.has(Dialect.Feature.PERCENT_DATE_FORMAT)?"%v":"IW");
            } else if (weekday(part.field)) {
                DayOfWeek first=firstNumberedDay(part.field,sourceWeekStart,offset);
                String nativeCode=weekdayCode(db,part.field,first,targetWeekStart);
                if (nativeCode!=null) mask.append(nativeCode);
                else {
                    if (civil==null) throw new SqlProblem("FORMAT_WEEKDAY_NUMBERING_REQUIRED",offset);
                    literal(mask,Integer.toString(weekdayNumber(civil,part.field,first)),db,offset);
                }
            } else {
                int i=Arrays.asList(FIELDS).indexOf(part.field);
                if (i<0 || i>=MYSQL_CODES.length()) throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",offset);
                if (db.has(Dialect.Feature.PERCENT_DATE_FORMAT)) mask.append('%').append(MYSQL_CODES.charAt(i));
                else mask.append(MODELS[i]);
            }
        }
        if (mask.length()==0) throw new SqlProblem("FORMAT_EMPTY_MODEL_REQUIRED",offset);
        if (mask.length()>renderLimit(db)) throw new SqlProblem("FORMAT_MASK_LENGTH_REQUIRED",offset);
        return mask.toString();
    }

    private static void literal(StringBuilder mask,String text,Dialect db,int offset) throws SqlProblem {
        if (text.isEmpty() || text.codePointCount(0,text.length())!=1)
            throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",offset);
        int cp=text.codePointAt(0);
        if (cp=='\'' || cp=='"' || cp=='\\' || Character.isISOControl(cp) ||
                cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE)
            throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",offset);
        if ("-:./ ".indexOf(cp)>=0) mask.append(text);
        else if (db.has(Dialect.Feature.PERCENT_DATE_FORMAT)) {
            if (cp=='%') mask.append('%');
            mask.append(text);
        } else if (db==Dialect.POSTGRESQL || cp>='0' && cp<='9') {
            // Join adjacent literal characters under one template quote pair.
            if (mask.length()>0 && mask.charAt(mask.length()-1)=='"') mask.setLength(mask.length()-1);
            else mask.append('"');
            mask.append(text).append('"');
        } else throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",offset);
    }

    boolean requiresUnicode() {
        for (Part part:parts) if (part.field==Field.LITERAL && part.literal.chars().anyMatch(c->c>127)) return true;
        return false;
    }

    private static boolean weekday(Field field) {
        return field==Field.WEEKDAY_SUNDAY_ZERO || field==Field.WEEKDAY_SUNDAY_ONE ||
                field==Field.WEEKDAY_MONDAY_ONE || field==Field.WEEKDAY_SESSION;
    }

    private static DayOfWeek firstNumberedDay(Field field,DayOfWeek sourceWeekStart,int at) throws SqlProblem {
        switch (field) {
            case WEEKDAY_SUNDAY_ZERO: case WEEKDAY_SUNDAY_ONE: return DayOfWeek.SUNDAY;
            case WEEKDAY_MONDAY_ONE: return DayOfWeek.MONDAY;
            case WEEKDAY_SESSION: if (sourceWeekStart!=null) return sourceWeekStart;
            default: throw new SqlProblem("FORMAT_WEEKDAY_SESSION_REQUIRED",at);
        }
    }

    private static int weekdayNumber(LocalDateTime civil,Field field,DayOfWeek first) {
        int zeroBased=Math.floorMod(civil.getDayOfWeek().getValue()-first.getValue(),7);
        return field==Field.WEEKDAY_SUNDAY_ZERO?zeroBased:zeroBased+1;
    }

    private static String weekdayCode(Dialect db,Field field,DayOfWeek first,DayOfWeek targetWeekStart) {
        if (field==Field.WEEKDAY_SUNDAY_ZERO) return db.has(Dialect.Feature.PERCENT_DATE_FORMAT)?"%w":null;
        if (db==Dialect.POSTGRESQL) return first==DayOfWeek.SUNDAY?"D":first==DayOfWeek.MONDAY?"ID":null;
        return db.has(Dialect.Feature.TERRITORY_WEEKDAY) && first==targetWeekStart?"D":null;
    }

    /** Only a known civil value can substantiate a constant weekday in a target mask. */
    TemporalFormat bindWeekday(LocalDateTime civil,DayOfWeek weekStart,int at) throws SqlProblem {
        if (parts.stream().noneMatch(part->weekday(part.field))) return this;
        List<Part> bound=new ArrayList<>(parts.size());
        if (civil==null) {
            for (Part part:parts) {
                if (part.field!=Field.WEEKDAY_SESSION) bound.add(part);
                else {
                    DayOfWeek first=firstNumberedDay(part.field,weekStart,at);
                    if (first!=DayOfWeek.SUNDAY && first!=DayOfWeek.MONDAY)
                        throw new SqlProblem("FORMAT_WEEKDAY_NUMBERING_REQUIRED",at);
                    bound.add(new Part(first==DayOfWeek.SUNDAY?Field.WEEKDAY_SUNDAY_ONE:Field.WEEKDAY_MONDAY_ONE,1,""));
                }
            }
            return new TemporalFormat(bound);
        }
        for (Part part:parts) bound.add(weekday(part.field)?new Part(Field.LITERAL,0,
                Integer.toString(weekdayNumber(civil,part.field,firstNumberedDay(part.field,weekStart,at)))):part);
        return new TemporalFormat(bound);
    }

    boolean requiresWeekdaySession() { return parts.stream().anyMatch(part->part.field==Field.WEEKDAY_SESSION); }

    YearBasis yearBasis() {
        boolean calendar=false,week=false;
        for (Part part:parts) {
            calendar|=part.field==Field.YEAR;
            week|=part.field==Field.ISO_YEAR;
        }
        return YearBasis.fields(calendar,week);
    }

    /** Fixed numeric fields and literal edges, without inventing a runtime value. */
    static final class DisplaySize {
        final int characters,bytes,leading,trailing;
        final boolean printable;
        DisplaySize(int characters,int bytes,int leading,int trailing,boolean printable) {
            this.characters=characters;
            this.bytes=bytes;
            this.leading=leading;
            this.trailing=trailing;
            this.printable=printable;
        }
        int units(boolean encoded,TextTrim.Side trim) {
            int size=encoded?bytes:characters;
            if (trim==null) return size;
            if (trim!=TextTrim.Side.TRAILING) size-=leading;
            if (trim!=TextTrim.Side.LEADING) size-=trailing;
            return Math.max(0,size);
        }
    }

    DisplaySize displaySize(int at) throws SqlProblem {
        int characters=0,bytes=0,leading=0,trailing=0;
        boolean printable=true;
        for (Part part:parts) {
            if (part.field==Field.ZONE_HOUR || part.field==Field.ZONE_MINUTE)
                throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",at);
            if (part.field!=Field.LITERAL) {
                characters+=part.digits;
                bytes+=part.digits;
                trailing=0;
                continue;
            }
            for (int i=0;i<part.literal.length();) {
                int cp=part.literal.codePointAt(i);
                if (cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE)
                    throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",at);
                if (cp==' ' && leading==characters) leading++;
                trailing=cp==' '?trailing+1:0;
                printable&=cp>=32 && cp<=126;
                bytes+=cp<128?1:cp<2048?2:cp<65536?3:4;
                characters++;
                i+=Character.charCount(cp);
            }
        }
        if (characters<1) throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",at);
        return new DisplaySize(characters,bytes,leading,trailing,printable);
    }

    String renderCivilDigits(LocalDateTime time,int at) throws SqlProblem {
        if (time==null) throw new SqlProblem("FORMAT_TIMESTAMP_VALUE_REQUIRED",at);
        StringBuilder result=new StringBuilder();
        for (Part part:parts) {
            int value;
            switch (part.field) {
                case LITERAL: result.append(part.literal); continue;
                case YEAR: value=time.getYear(); break;
                case MONTH: value=time.getMonthValue(); break;
                case DAY: value=time.getDayOfMonth(); break;
                case HOUR24: value=time.getHour(); break;
                case HOUR12: value=(time.getHour()+11)%12+1; break;
                case MERIDIEM:
                    result.append(time.getHour()<12?part.literal:part.literal.replace('A','P').replace('a','p'));
                    continue;
                case MINUTE: value=time.getMinute(); break;
                case SECOND: value=time.getSecond(); break;
                case ISO_YEAR: value=time.get(IsoFields.WEEK_BASED_YEAR); break;
                case ISO_WEEK: value=time.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR); break;
                case WEEKDAY_SUNDAY_ZERO: case WEEKDAY_SUNDAY_ONE: case WEEKDAY_MONDAY_ONE: case WEEKDAY_SESSION:
                    value=weekdayNumber(time,part.field,firstNumberedDay(part.field,null,at)); break;
                case FRACTION:
                    String nanos=Integer.toString(1_000_000_000+time.getNano());
                    result.append(nanos,1,1+part.digits);
                    continue;
                default: throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",at);
            }
            String digits=Integer.toString(value);
            for (int n=digits.length();n<part.digits;n++) result.append('0');
            result.append(digits);
        }
        return result.toString();
    }

    // Literal ASCII occupies positive positions. Each field digit carries its
    // own negative identity so a slice cannot splice two partial years together.
    int[] displayPositions(int at) throws SqlProblem {
        DisplaySize size=displaySize(at);
        if (!size.printable || size.characters>TextValue.MAX_UNITS)
            throw new SqlProblem("DATE_PARSE_SLICE_REQUIRED",at);
        int[] positions=new int[size.characters];
        int index=0;
        for (Part part:parts) {
            switch (part.field) {
                case LITERAL:
                    for (int i=0;i<part.literal.length();i++) positions[index++]=part.literal.charAt(i);
                    break;
                case MERIDIEM:
                    // Slicing can discard the marker. Its letters can never
                    // be a digit, trim space or a date field.
                    for (int i=0;i<part.digits;i++) positions[index++]=Character.MAX_CODE_POINT+1;
                    break;
                case YEAR: case MONTH: case DAY: case HOUR24: case HOUR12: case MINUTE: case SECOND: case FRACTION:
                    for (int i=0;i<part.digits;i++) positions[index++]=-1-(part.field.ordinal()*10+i);
                    break;
                default: throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
            }
        }
        return positions;
    }

    // A surviving digit belongs to a field position or is a literal.
    // Keep complete two-digit fields together. A sliced final digit may
    // still reach 9 even when the complete field has a smaller maximum.
    static NumericRange numericSlice(int[] positions) {
        if (positions.length==0 || positions.length>38) return null;
        StringBuilder low=new StringBuilder(),high=new StringBuilder();
        for (int i=0;i<positions.length;i++) {
            int code=positions[i];
            if (code>=0) {
                if (code<'0' || code>'9') return null;
                low.append((char)code);
                high.append((char)code);
                continue;
            }
            int index=-1-code;
            if (index/10>=POSITION_FIELDS.length) return null;
            int max=99;
            if (index%10==0) {
                switch (POSITION_FIELDS[index/10]) {
                    case HOUR12: case MONTH: max=12; break;
                    case DAY: max=31; break;
                    case HOUR24: max=23; break;
                    case MINUTE: case SECOND: max=59; break;
                    default: break;
                }
            }
            if (max<99 && i+1<positions.length && positions[i+1]==code-1) {
                low.append(POSITION_FIELDS[index/10]==Field.HOUR12?"01":"00");
                high.append(max);
                i++;
            } else {
                low.append('0');
                high.append(max/10);
            }
        }
        return new NumericRange(new java.math.BigDecimal(low.toString()),new java.math.BigDecimal(high.toString()),0);
    }

    /** Exact, complete Gregorian fields, without the dialect's permissive input shortcuts. */
    LocalDate parseCivilDate(String input,int at) throws SqlProblem {
        Set<Field> seen=EnumSet.noneOf(Field.class);
        int offset=0,year=0,month=0,day=0;
        for (Part part:parts) {
            if (part.field==Field.LITERAL) {
                if (part.literal.length()!=1 || "-./".indexOf(part.literal.charAt(0))<0)
                    throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
                if (input!=null && !input.startsWith(part.literal,offset))
                    throw new SqlProblem("DATE_PARSE_TEXT_REQUIRED",at);
                offset++;
                continue;
            }
            if ((part.field!=Field.YEAR && part.field!=Field.MONTH && part.field!=Field.DAY) || !seen.add(part.field))
                throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
            if (input==null) continue;
            int end=offset+part.digits;
            if (end>input.length()) throw new SqlProblem("DATE_PARSE_TEXT_REQUIRED",at);
            String digits=input.substring(offset,end);
            if (!digits.matches("[0-9]+")) throw new SqlProblem("DATE_PARSE_TEXT_REQUIRED",at);
            int value=Integer.parseInt(digits);
            if (part.field==Field.YEAR) year=value;
            else if (part.field==Field.MONTH) month=value;
            else day=value;
            offset=end;
        }
        if (seen.size()!=3) throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
        if (input==null) return null;
        if (offset!=input.length() || year<1583 || year>9998)
            throw new SqlProblem("DATE_PARSE_TEXT_REQUIRED",at);
        try { return LocalDate.of(year,month,day); }
        catch (DateTimeException invalid) { throw new SqlProblem("DATE_PARSE_INVALID_CALENDAR_REQUIRED",at); }
    }

    static int renderLimit(Dialect db) { return db==Dialect.ORACLE?22:512; }

    static TemporalFormat parse(String mask, Dialect db, int offset) throws SqlProblem {
        return parse(mask,db,offset,null);
    }

    static TemporalFormat parse(String mask,Dialect db,int offset,Integer precision) throws SqlProblem {
        if (mask==null || mask.isEmpty() || db==null) throw new SqlProblem("FORMAT_MODEL_UNRESOLVED",offset);
        // Value flow and fallback diagnostics also parse literals directly.
        // Bound the number of parts before allocating any per-character nodes.
        if (mask.length()>512) throw new SqlProblem("FORMAT_MASK_LENGTH_REQUIRED",offset);
        List<Part> result = new ArrayList<>();
        for (int i = 0; i < mask.length();) {
            char c = mask.charAt(i);
            if (db.has(Dialect.Feature.PERCENT_DATE_FORMAT)) {
                if (c != '%') {
                    int end=i+Character.charCount(mask.codePointAt(i));
                    result.add(new Part(Field.LITERAL,0,mask.substring(i,end)));
                    i=end;
                } else {
                    if (++i == mask.length()) throw new SqlProblem("FORMAT_MODEL_UNRESOLVED", offset);
                    char spec = mask.charAt(i++);
                    int n = MYSQL_CODES.indexOf(spec=='S'?'s':spec);
                    if (spec == '%') result.add(new Part(Field.LITERAL, 0, "%"));
                    else if (spec=='h' || spec=='I') result.add(new Part(Field.HOUR12,2,""));
                    else if (spec=='T' || spec=='r') {
                        result.add(new Part(spec=='r'?Field.HOUR12:Field.HOUR24,2,""));
                        result.add(new Part(Field.LITERAL,0,":"));
                        result.add(new Part(Field.MINUTE,2,""));
                        result.add(new Part(Field.LITERAL,0,":"));
                        result.add(new Part(Field.SECOND,2,""));
                        if (spec=='r') {
                            result.add(new Part(Field.LITERAL,0," "));
                            result.add(meridiem("AM",db,offset));
                        }
                    }
                    else if (spec=='p') result.add(meridiem("AM",db,offset));
                    else if (spec == 'f') result.add(new Part(Field.FRACTION, 6, ""));
                    else if (spec == 'w') result.add(new Part(Field.WEEKDAY_SUNDAY_ZERO,1,""));
                    else if (spec == 'x') result.add(new Part(Field.ISO_YEAR,4,""));
                    else if (spec == 'v') result.add(new Part(Field.ISO_WEEK,2,""));
                    else if (n >= 0) result.add(field(n));
                    else throw new SqlProblem("FORMAT_MODEL_UNRESOLVED", offset);
                }
            } else if (c == '"') {
                int end = mask.indexOf('"', i + 1);
                if (end < 0) throw new SqlProblem("FORMAT_MODEL_UNRESOLVED", offset);
                if (end==i+1) throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",offset);
                for (int at=i+1;at<end;) {
                    int next=at+Character.charCount(mask.codePointAt(at));
                    result.add(new Part(Field.LITERAL,0,mask.substring(at,next)));
                    at=next;
                }
                i = end + 1;
            } else if (!Character.isLetter(c) && !Character.isDigit(c)) {
                int end=i+Character.charCount(mask.codePointAt(i));
                result.add(new Part(Field.LITERAL,0,mask.substring(i,end)));
                i=end;
            } else if (db==Dialect.POSTGRESQL && (Token.matches(mask,i,"MS") || Token.matches(mask,i,"US"))) {
                result.add(new Part(Field.FRACTION,Token.upper(c)=='M'?3:6,""));
                i+=2;
            } else if ((db==Dialect.POSTGRESQL || db==Dialect.ORACLE) && Token.matches(mask,i,"HH") &&
                    !Token.matches(mask,i,"HH24")) {
                result.add(new Part(Field.HOUR12,2,""));
                i+=Token.matches(mask,i,"HH12")?4:2;
            } else if (Token.matches(mask,i,"AM") || Token.matches(mask,i,"PM") ||
                    Token.matches(mask,i,"A.M.") || Token.matches(mask,i,"P.M.")) {
                int end=i+(mask.charAt(i+1)=='.'?4:2);
                result.add(meridiem(mask.substring(i,end),db,offset));
                i=end;
            } else if (Token.matches(mask,i,"FF")) {
                i += 2;
                int digits;
                if (i<mask.length() && mask.charAt(i)>='1' && mask.charAt(i)<='9') digits=mask.charAt(i++)-'0';
                else if (db==Dialect.ORACLE && precision!=null && precision>0 && precision<=9 &&
                        (i==mask.length() || mask.charAt(i)!='0')) digits=precision;
                else throw new SqlProblem("FRACTION_PRECISION_REQUIRED",offset);
                if (db == Dialect.POSTGRESQL && digits > 6) throw new SqlProblem("FORMAT_PRECISION_LOSS", offset);
                result.add(new Part(Field.FRACTION, digits, ""));
            } else {
                int n = 0;
                while (n < MODELS.length && !Token.matches(mask,i,MODELS[n])) n++;
                if (n < MODELS.length) {
                    result.add(field(n));
                    i += MODELS[n].length();
                } else if (db==Dialect.POSTGRESQL && Token.matches(mask,i,"ID")) {
                    result.add(new Part(Field.WEEKDAY_MONDAY_ONE,1,""));
                    i+=2;
                } else if ((db==Dialect.POSTGRESQL || db.has(Dialect.Feature.TERRITORY_WEEKDAY)) && Token.upper(c)=='D') {
                    result.add(new Part(db==Dialect.POSTGRESQL?Field.WEEKDAY_SUNDAY_ONE:Field.WEEKDAY_SESSION,1,""));
                    i++;
                } else throw new SqlProblem("FORMAT_MODEL_UNRESOLVED", offset);
            }
        }
        return new TemporalFormat(result);
    }

    // The token names the display convention. It does not force AM or PM.
    // MariaDB %p follows lc_time_names. Never infer it from MySQL.
    private static Part meridiem(String token,Dialect db,int at) throws SqlProblem {
        if (db!=Dialect.POSTGRESQL && db!=Dialect.MYSQL)
            throw new SqlProblem("FORMAT_MERIDIEM_PROFILE_REQUIRED",at);
        String style=token.replace('P','A').replace('p','a');
        if (!style.equals("AM") && !style.equals("am") && !style.equals("A.M.") && !style.equals("a.m."))
            throw new SqlProblem("FORMAT_MERIDIEM_PROFILE_REQUIRED",at);
        return new Part(Field.MERIDIEM,style.length(),style);
    }

    private static Part field(int n) { return new Part(FIELDS[n], FIELDS[n]==Field.YEAR || FIELDS[n]==Field.ISO_YEAR ? 4 : 2, ""); }

    /** Only direct native formatting with the same fields and literal bytes is considered here. */
    boolean directlyRepresentable(Dialect target) {
        if (target == Dialect.SQLSERVER || target == Dialect.TIBERO) return false;
        for (Part part : parts) {
            if (part.field==Field.MERIDIEM && target!=Dialect.POSTGRESQL &&
                    !(target==Dialect.MYSQL && part.literal.equals("AM"))) return false;
            if (target.has(Dialect.Feature.PERCENT_DATE_FORMAT) && (part.field==Field.ZONE_HOUR || part.field==Field.ZONE_MINUTE)) return false;
            if (weekday(part.field) && !(target==Dialect.POSTGRESQL && part.field!=Field.WEEKDAY_SUNDAY_ZERO &&
                    part.field!=Field.WEEKDAY_SESSION || target.has(Dialect.Feature.PERCENT_DATE_FORMAT) && part.field==Field.WEEKDAY_SUNDAY_ZERO)) return false;
            if (part.field != Field.FRACTION) continue;
            if (target.has(Dialect.Feature.PERCENT_DATE_FORMAT) && part.digits != 6) return false;
            if (target == Dialect.POSTGRESQL && part.digits > 6) return false;
        }
        return true;
    }
}
