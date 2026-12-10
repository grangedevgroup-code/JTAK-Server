package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The Resource model with the public API plugins compile against. */
public class Resource implements Serializable, Comparable<Resource> {
    private static final long serialVersionUID = 1L;

    private Integer id;
    private String filename;
    private List<String> keywords = new ArrayList<>();
    private String mimeType;
    private String contentType;
    private String name;
    private Date submissionTime;
    private String submitter;
    private String uid;
    private String hash;
    private Long size;
    private String creatorUid;
    private String tool;
    private Double latitude;
    private Double longitude;
    private org.locationtech.jts.geom.Point location;
    private Double altitude;
    private String groupVector;
    private Long expiration;
    private NavigableSet<String> groups = new TreeSet<>();

    public Resource() {
    }

    public Integer getId() {
        return id;
    }

    public void setId(Integer id) {
        this.id = id;
    }

    public String getFilename() {
        return filename;
    }

    public void setFilename(String filename) {
        this.filename = filename;
    }

    public List<String> getKeywords() {
        return keywords;
    }

    public void setKeywords(List<String> keywords) {
        this.keywords = keywords;
    }

    public String getMimeType() {
        return mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Date getSubmissionTime() {
        return submissionTime;
    }

    public void setSubmissionTime(Date submissionTime) {
        this.submissionTime = submissionTime;
    }

    public String getSubmitter() {
        return submitter;
    }

    public void setSubmitter(String submitter) {
        this.submitter = submitter;
    }

    public String getUid() {
        return uid;
    }

    public void setUid(String uid) {
        this.uid = uid;
    }

    public String getHash() {
        return hash;
    }

    public void setHash(String hash) {
        this.hash = hash;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public String getCreatorUid() {
        return creatorUid;
    }

    public void setCreatorUid(String creatorUid) {
        this.creatorUid = creatorUid;
    }

    public String getTool() {
        return tool;
    }

    public void setTool(String tool) {
        this.tool = tool;
    }

    public Double getLatitude() {
        return latitude;
    }

    public void setLatitude(Double latitude) {
        this.latitude = latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public void setLongitude(Double longitude) {
        this.longitude = longitude;
    }

    public org.locationtech.jts.geom.Point getLocation() {
        return location;
    }

    public void setLocation(org.locationtech.jts.geom.Point location) {
        this.location = location;
    }

    public Double getAltitude() {
        return altitude;
    }

    public void setAltitude(Double altitude) {
        this.altitude = altitude;
    }

    public String getGroupVector() {
        return groupVector;
    }

    public void setGroupVector(String groupVector) {
        this.groupVector = groupVector;
    }

    public Long getExpiration() {
        return expiration;
    }

    public void setExpiration(Long expiration) {
        this.expiration = expiration;
    }

    public NavigableSet<String> getGroups() {
        return groups;
    }

    public void setGroups(NavigableSet<String> groups) {
        this.groups = groups;
    }

    public Resource(String hash) {
        this.hash = hash;
    }

    public Resource(
            String filename,
            String hash,
            String keywordsString,
            Long size,
            String mimeType,
            Date submissionTime,
            String submitter,
            Long expiration) {
        this.filename = filename;
        this.name = filename;
        this.hash = hash;
        if (keywordsString != null && !keywordsString.isEmpty()) {
            this.keywords = new ArrayList<>(Arrays.asList(keywordsString.split(",")));
        }
        this.size = size;
        this.mimeType = mimeType;
        this.submissionTime = submissionTime;
        this.submitter = submitter;
        this.expiration = expiration;
    }

    public Resource(com.bbn.marti.sync.Metadata m) {
        this.hash = m.getHash();
        this.uid = m.getUid();
        this.name = m.getFirst(com.bbn.marti.sync.Metadata.Field.Name);
        this.filename = this.name;
        this.mimeType = m.getFirst(com.bbn.marti.sync.Metadata.Field.MIMEType);
        this.submitter = m.getFirst(com.bbn.marti.sync.Metadata.Field.SubmissionUser);
        this.creatorUid = m.getFirst(com.bbn.marti.sync.Metadata.Field.CreatorUid);
        this.tool = m.getFirst(com.bbn.marti.sync.Metadata.Field.Tool);
        this.expiration = m.getExpiration();
        Integer s = m.getSize();
        this.size = s == null ? null : s.longValue();
        String[] kw = m.getKeywords();
        this.keywords = kw == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(kw));
    }

    public com.bbn.marti.sync.Metadata toMetadata() {
        com.bbn.marti.sync.Metadata m = new com.bbn.marti.sync.Metadata();
        m.set(com.bbn.marti.sync.Metadata.Field.Hash, hash);
        m.set(com.bbn.marti.sync.Metadata.Field.UID, uid);
        m.set(com.bbn.marti.sync.Metadata.Field.Name, name != null ? name : filename);
        m.set(com.bbn.marti.sync.Metadata.Field.MIMEType, mimeType);
        m.set(com.bbn.marti.sync.Metadata.Field.SubmissionUser, submitter);
        m.set(com.bbn.marti.sync.Metadata.Field.CreatorUid, creatorUid);
        m.set(com.bbn.marti.sync.Metadata.Field.Tool, tool);
        if (size != null) {
            m.set(com.bbn.marti.sync.Metadata.Field.Size, String.valueOf(size));
        }
        if (expiration != null) {
            m.set(com.bbn.marti.sync.Metadata.Field.EXPIRATION, expiration);
        }
        if (keywords != null) {
            m.set(com.bbn.marti.sync.Metadata.Field.Keywords, keywords.toArray(new String[0]));
        }
        return m;
    }

    @Override
    public int hashCode() {
        return Objects.hash(hash);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Resource r && Objects.equals(hash, r.hash);
    }

    @Override
    public int compareTo(Resource o) {
        return String.valueOf(hash).compareTo(String.valueOf(o.hash));
    }

    @Override
    public String toString() {
        return "Resource [name=" + name + ", hash=" + hash + "]";
    }

}
