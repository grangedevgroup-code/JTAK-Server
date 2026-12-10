package com.bbn.marti.sync;

import com.bbn.security.web.MartiValidatorConstants;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import java.io.Serializable;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The metadata of one stored file, keyed by field. */
public class Metadata implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int DEFAULT_FIELD_LENGTH = 255;

    /** The metadata fields the server knows. */
    public enum Field {
        Altitude(false, false),
        DownloadPath(false, true),
        Keywords(true, false),
        Latitude(false, false),
        Longitude(false, false),
        Hash(false, true),
        MIMEType(false, false),
        Name(false, false),
        Permissions(true, false),
        Size(false, true),
        Remarks(false, false),
        SubmissionUser(false, true),
        PrimaryKey(false, true),
        SubmissionDateTime(false, true),
        UID(false, false),
        Contacts(true, false),
        CreatorUid(false, false),
        Tool(false, false),
        EXPIRATION(false, false),
        PluginClassName(false, false),
        Groups(true, false),
        MissionName(false, false);

        public final MartiValidatorConstants.Regex validationType;
        public final int maximumLength;
        public final boolean isArray;
        public final boolean isMachineGenerated;

        Field(boolean isArray, boolean isMachineGenerated) {
            this.validationType = MartiValidatorConstants.Regex.MartiSafeString;
            this.maximumLength = DEFAULT_FIELD_LENGTH;
            this.isArray = isArray;
            this.isMachineGenerated = isMachineGenerated;
        }

        /** The field whose name matches, ignoring case, or null. */
        public static Field fromString(String s) {
            for (Field f : values()) {
                if (f.name().equalsIgnoreCase(s)) {
                    return f;
                }
            }
            return null;
        }
    }

    private final Map<Field, String[]> fields = new EnumMap<>(Field.class);

    public static Metadata copy(Metadata m) {
        Metadata c = new Metadata();
        m.fields.forEach((k, v) -> c.fields.put(k, v.clone()));
        return c;
    }

    public static Metadata fromJSON(JSONObject o) {
        Metadata m = new Metadata();
        for (Object k : o.keySet()) {
            Field f = Field.fromString(String.valueOf(k));
            if (f == null) {
                continue;
            }
            Object v = o.get(k);
            if (v instanceof List<?> l) {
                m.fields.put(f, l.stream().map(String::valueOf).toArray(String[]::new));
            } else if (v != null) {
                m.fields.put(f, new String[] {String.valueOf(v)});
            }
        }
        return m;
    }

    public static Metadata fromSingleStringMap(Map<Field, String> map) {
        Metadata m = new Metadata();
        map.forEach((k, v) -> {
            if (v != null) {
                m.fields.put(k, new String[] {v});
            }
        });
        return m;
    }

    public static Metadata fromMap(Map<Field, String[]> map) {
        Metadata m = new Metadata();
        map.forEach((k, v) -> {
            if (v != null) {
                m.fields.put(k, v.clone());
            }
        });
        return m;
    }

    public static Metadata[] fromJSON(String json) {
        try {
            Object o = new JSONParser().parse(json);
            if (o instanceof JSONArray a) {
                Metadata[] out = new Metadata[a.size()];
                for (int i = 0; i < a.size(); i++) {
                    out[i] = fromJSON((JSONObject) a.get(i));
                }
                return out;
            }
            if (o instanceof JSONObject j) {
                return new Metadata[] {fromJSON(j)};
            }
        } catch (ParseException | ClassCastException e) {
            return new Metadata[0];
        }
        return new Metadata[0];
    }

    public Map<Field, String[]> getFields() {
        return fields;
    }

    public String[] getAll(Field f) {
        return fields.get(f);
    }

    public String getFirst(Field f) {
        String[] v = fields.get(f);
        return v == null || v.length == 0 ? null : v[0];
    }

    public String getFirstSafely(Field f) {
        String v = getFirst(f);
        return v == null ? "" : v;
    }

    private Double dbl(Field f) {
        String v = getFirst(f);
        try {
            return v == null ? null : Double.valueOf(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public double getAltitude() {
        Double d = dbl(Field.Altitude);
        return d == null ? Double.NaN : d;
    }

    public String[] getKeywords() {
        return fields.get(Field.Keywords);
    }

    public Double getLatitude() {
        return dbl(Field.Latitude);
    }

    public Double getLongitude() {
        return dbl(Field.Longitude);
    }

    public String getHash() {
        return getFirst(Field.Hash);
    }

    public int getNumberOfKeys() {
        return fields.size();
    }

    public String getPointString() {
        Double lat = getLatitude();
        Double lon = getLongitude();
        return lat == null || lon == null ? null : "POINT(" + lon + " " + lat + ")";
    }

    public Integer getPrimaryKey() {
        Double d = dbl(Field.PrimaryKey);
        return d == null ? null : d.intValue();
    }

    public Integer getSize() {
        Double d = dbl(Field.Size);
        return d == null ? null : d.intValue();
    }

    public Long getExpiration() {
        Double d = dbl(Field.EXPIRATION);
        return d == null ? null : d.longValue();
    }

    public String getUid() {
        return getFirst(Field.UID);
    }

    public String getPluginClassName() {
        return getFirst(Field.PluginClassName);
    }

    /** Whether every field of the other metadata has the same values here. */
    public boolean isSupersetOf(Metadata other) {
        for (Map.Entry<Field, String[]> e : other.fields.entrySet()) {
            if (!Arrays.asList(Objects.requireNonNullElse(fields.get(e.getKey()), new String[0]))
                    .containsAll(Arrays.asList(e.getValue()))) {
                return false;
            }
        }
        return true;
    }

    /** Whether any of the given fields holds the value. */
    public boolean matches(Collection<Field> keys, Object value) {
        for (Field f : keys) {
            String[] v = fields.get(f);
            if (v != null && Arrays.asList(v).contains(String.valueOf(value))) {
                return true;
            }
        }
        return false;
    }

    public void set(Field f, String value) {
        if (value == null) {
            fields.remove(f);
        } else {
            fields.put(f, new String[] {value});
        }
    }

    public void set(Field f, String[] values) {
        if (values == null) {
            fields.remove(f);
        } else {
            fields.put(f, values.clone());
        }
    }

    public void set(Field f, Double value) {
        set(f, value == null ? null : value.toString());
    }

    public void set(Field f, Long value) {
        set(f, value == null ? null : value.toString());
    }

    @SuppressWarnings("unchecked")
    public JSONObject toJSONObject() {
        JSONObject o = new JSONObject();
        fields.forEach((k, v) -> {
            if (k.isArray) {
                JSONArray a = new JSONArray();
                a.addAll(Arrays.asList(v));
                o.put(k.name(), a);
            } else if (v.length > 0) {
                o.put(k.name(), v[0]);
            }
        });
        return o;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Metadata m) || m.fields.size() != fields.size()) {
            return false;
        }
        for (Map.Entry<Field, String[]> e : fields.entrySet()) {
            if (!Arrays.equals(e.getValue(), m.fields.get(e.getKey()))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        return Objects.hash(getHash(), getUid());
    }

    @Override
    public String toString() {
        return toJSONObject().toJSONString();
    }
}
