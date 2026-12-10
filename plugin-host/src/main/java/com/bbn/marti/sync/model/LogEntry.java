package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The LogEntry model with the public API plugins compile against. */
public class LogEntry implements Serializable, Comparable<LogEntry> {
    private static final long serialVersionUID = 1L;

    private String id;
    private String content;
    private String creatorUid;
    private Set<String> missionNames = new TreeSet<>();
    private Date servertime;
    private String entryUid;
    private Date dtg;
    private Date created;
    private Set<String> contentHashes = new TreeSet<>();
    private Set<String> keywords = new TreeSet<>();

    public LogEntry() {
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getCreatorUid() {
        return creatorUid;
    }

    public void setCreatorUid(String creatorUid) {
        this.creatorUid = creatorUid;
    }

    public Set<String> getMissionNames() {
        return missionNames;
    }

    public void setMissionNames(Set<String> missionNames) {
        this.missionNames = missionNames;
    }

    public Date getServertime() {
        return servertime;
    }

    public void setServertime(Date servertime) {
        this.servertime = servertime;
    }

    public String getEntryUid() {
        return entryUid;
    }

    public void setEntryUid(String entryUid) {
        this.entryUid = entryUid;
    }

    public Date getDtg() {
        return dtg;
    }

    public void setDtg(Date dtg) {
        this.dtg = dtg;
    }

    public Date getCreated() {
        return created;
    }

    public void setCreated(Date created) {
        this.created = created;
    }

    public Set<String> getContentHashes() {
        return contentHashes;
    }

    public void setContentHashes(Set<String> contentHashes) {
        this.contentHashes = contentHashes;
    }

    public Set<String> getKeywords() {
        return keywords;
    }

    public void setKeywords(Set<String> keywords) {
        this.keywords = keywords;
    }

    public LogEntry(String content, String creatorUid, Date dtg) {
        this.content = content;
        this.creatorUid = creatorUid;
        this.dtg = dtg;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, content, creatorUid, missionNames, servertime, entryUid);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof LogEntry x
                && Objects.equals(id, x.id)
                && Objects.equals(content, x.content)
                && Objects.equals(creatorUid, x.creatorUid)
                && Objects.equals(missionNames, x.missionNames)
                && Objects.equals(servertime, x.servertime)
                && Objects.equals(entryUid, x.entryUid);
    }

    @Override
    public int compareTo(LogEntry o) {
        return toString().compareTo(o.toString());
    }

    @Override
    public String toString() {
        return "LogEntry ["
                + "id="
                + id
                + ", "
                + "content="
                + content
                + ", "
                + "creatorUid="
                + creatorUid
                + ", "
                + "missionNames="
                + missionNames
                + ", "
                + "servertime="
                + servertime
                + ", "
                + "entryUid="
                + entryUid
                + "]";
    }

}
