package net.teamfruit.eewbot.entity.jma;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlElementWrapper;
import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlProperty;
import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlRootElement;
import net.teamfruit.eewbot.entity.Entity;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

@SuppressWarnings("unused")
@JacksonXmlRootElement(localName = "Report")
@JsonIgnoreProperties(ignoreUnknown = true)
public abstract class AbstractJMAReport implements Entity, JMAReport {

    @JacksonXmlProperty(localName = "Control")
    protected Control control;

    @JacksonXmlProperty(localName = "Head")
    protected Head head;

    // Either the decoded XML, or its UTF-8 bytes still waiting to be decoded on first use.
    // rawData is always published before rawDataBytes is cleared; see getRawData().
    @JsonIgnore
    private volatile String rawData;
    @JsonIgnore
    private transient volatile byte[] rawDataBytes;

    public Control getControl() {
        return this.control;
    }

    public Head getHead() {
        return this.head;
    }

    /** Decodes lazily when the XML was given as bytes, so the decode stays off the receive path. */
    @JsonIgnore
    public String getRawData() {
        String data = this.rawData;
        if (data != null)
            return data;
        byte[] bytes = this.rawDataBytes;
        if (bytes == null)
            // Another thread may have decoded and cleared the bytes after our first read.
            return this.rawData;
        data = new String(bytes, StandardCharsets.UTF_8);
        this.rawData = data;
        this.rawDataBytes = null;
        return data;
    }

    @JsonIgnore
    public void setRawData(String rawData) {
        this.rawDataBytes = null;
        this.rawData = rawData;
    }

    /** Keeps the UTF-8 XML as is; {@link #getRawData()} decodes it on first use. Takes ownership of the array. */
    @JsonIgnore
    public void setRawDataUtf8(byte[] rawData) {
        this.rawData = null;
        this.rawDataBytes = rawData;
    }

    @Override
    public String getHeadTitle() {
        return getHead().getTitle();
    }

    @Override
    public Instant getDateTime() {
        return getControl().getDateTime();
    }

    @Override
    public JMAStatus getStatus() {
        return getControl().getStatus();
    }

    @Override
    public String getEditorialOffice() {
        return getControl().getEditorialOffice();
    }

    @Override
    public String getPublishingOffice() {
        return getControl().getPublishingOffice();
    }

    @Override
    public Instant getReportDateTime() {
        return getHead().getReportDateTime();
    }

    @Override
    public String getEventId() {
        return getHead().getEventID();
    }

    @Override
    public JMAInfoType getInfoType() {
        return getHead().getInfoType();
    }

    @Override
    public String getSerial() {
        return getHead().getSerial();
    }

    @Override
    public String getInfoKind() {
        return getHead().getInfoKind();
    }

    @Override
    public String getInfoKindVersion() {
        return getHead().getInfoKindVersion();
    }

    public static class Control {

        @JacksonXmlProperty(localName = "Title")
        private String title;

        @JacksonXmlProperty(localName = "DateTime")
        private Instant dateTime;

        @JacksonXmlProperty(localName = "Status")
        private JMAStatus status;

        @JacksonXmlProperty(localName = "EditorialOffice")
        private String editorialOffice;

        @JacksonXmlProperty(localName = "PublishingOffice")
        private String publishingOffice;

        public String getTitle() {
            return this.title;
        }

        public Instant getDateTime() {
            return this.dateTime;
        }

        public JMAStatus getStatus() {
            return this.status;
        }

        public String getEditorialOffice() {
            return this.editorialOffice;
        }

        public String getPublishingOffice() {
            return this.publishingOffice;
        }

        @Override
        public String toString() {
            return "Control{" +
                    "title='" + this.title + '\'' +
                    ", dateTime='" + this.dateTime + '\'' +
                    ", status=" + this.status +
                    ", editorialOffice='" + this.editorialOffice + '\'' +
                    ", publishingOffice='" + this.publishingOffice + '\'' +
                    '}';
        }
    }

    public static class Head {

        @JacksonXmlProperty(localName = "Title")
        private String title;

        @JacksonXmlProperty(localName = "ReportDateTime")
        private Instant reportDateTime;

        @JacksonXmlProperty(localName = "TargetDateTime")
        private @Nullable Instant targetDateTime;

        @JacksonXmlProperty(localName = "TargetDTDubious")
        private @Nullable String targetDTDubious;

        @JacksonXmlProperty(localName = "TargetDuration")
        private @Nullable String targetDuration;

        @JacksonXmlProperty(localName = "ValidDateTime")
        private @Nullable String validDateTime;

        @JacksonXmlProperty(localName = "EventID")
        private String eventID;

        @JacksonXmlProperty(localName = "InfoType")
        private JMAInfoType infoType;

        @JacksonXmlProperty(localName = "Serial")
        private String serial;

        @JacksonXmlProperty(localName = "InfoKind")
        private String infoKind;

        @JacksonXmlProperty(localName = "InfoKindVersion")
        private String infoKindVersion;

        @JacksonXmlProperty(localName = "Headline")
        private Headline headline;

        public String getTitle() {
            return this.title;
        }

        public Instant getReportDateTime() {
            return this.reportDateTime;
        }

        @Nullable
        public Instant getTargetDateTime() {
            return this.targetDateTime;
        }

        @Nullable
        public String getTargetDTDubious() {
            return this.targetDTDubious;
        }

        @Nullable
        public String getTargetDuration() {
            return this.targetDuration;
        }

        @Nullable
        public String getValidDateTime() {
            return this.validDateTime;
        }

        public String getEventID() {
            return this.eventID;
        }

        public JMAInfoType getInfoType() {
            return this.infoType;
        }

        public String getSerial() {
            return this.serial;
        }

        public String getInfoKind() {
            return this.infoKind;
        }

        public String getInfoKindVersion() {
            return this.infoKindVersion;
        }

        public Headline getHeadline() {
            return this.headline;
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Headline {

            @JacksonXmlProperty(localName = "Text")
            private String text;

            @JacksonXmlProperty(localName = "Information")
            @JacksonXmlElementWrapper(useWrapping = false)
            private @Nullable List<Information> informations;

            public String getText() {
                return this.text;
            }

            @Nullable
            public List<Information> getInformations() {
                return this.informations;
            }

            @JsonIgnoreProperties(ignoreUnknown = true)
            public static class Information {

                @JacksonXmlProperty(isAttribute = true)
                private @Nullable String type;

                @JacksonXmlProperty(localName = "Item")
                @JacksonXmlElementWrapper(useWrapping = false)
                private @Nullable List<Item> items;

                @Nullable
                public String getType() {
                    return this.type;
                }

                @Nullable
                public List<Item> getItems() {
                    return this.items;
                }

                @Override
                public String toString() {
                    return "Information{" +
                            "type='" + this.type + '\'' +
                            ", items=" + this.items +
                            '}';
                }
            }

            @JsonIgnoreProperties(ignoreUnknown = true)
            public static class Item {

                @JacksonXmlProperty(localName = "Kind")
                private @Nullable Kind kind;

                @JacksonXmlProperty(localName = "LastKind")
                private @Nullable Kind lastKind;

                @JacksonXmlProperty(localName = "Areas")
                private @Nullable Areas areas;

                @Nullable
                public Kind getKind() {
                    return this.kind;
                }

                @Nullable
                public Kind getLastKind() {
                    return this.lastKind;
                }

                @Nullable
                public Areas getAreas() {
                    return this.areas;
                }

                @Override
                public String toString() {
                    return "Item{" +
                            "kind=" + this.kind +
                            ", lastKind=" + this.lastKind +
                            ", areas=" + this.areas +
                            '}';
                }
            }

            @JsonIgnoreProperties(ignoreUnknown = true)
            public static class Kind {

                @JacksonXmlProperty(localName = "Name")
                private @Nullable String name;

                @JacksonXmlProperty(localName = "Code")
                private @Nullable String code;

                @Nullable
                public String getName() {
                    return this.name;
                }

                @Nullable
                public String getCode() {
                    return this.code;
                }

                @Override
                public String toString() {
                    return "Kind{" +
                            "name='" + this.name + '\'' +
                            ", code='" + this.code + '\'' +
                            '}';
                }
            }

            @JsonIgnoreProperties(ignoreUnknown = true)
            public static class Areas {

                @JacksonXmlProperty(isAttribute = true)
                private @Nullable String codeType;

                @JacksonXmlProperty(localName = "Area")
                @JacksonXmlElementWrapper(useWrapping = false)
                private @Nullable List<Area> areas;

                @Nullable
                public String getCodeType() {
                    return this.codeType;
                }

                @Nullable
                public List<Area> getAreas() {
                    return this.areas;
                }

                @Override
                public String toString() {
                    return "Areas{" +
                            "codeType='" + this.codeType + '\'' +
                            ", areas=" + this.areas +
                            '}';
                }
            }

            @JsonIgnoreProperties(ignoreUnknown = true)
            public static class Area {

                @JacksonXmlProperty(localName = "Name")
                private @Nullable String name;

                @JacksonXmlProperty(localName = "Code")
                private @Nullable String code;

                @Nullable
                public String getName() {
                    return this.name;
                }

                @Nullable
                public String getCode() {
                    return this.code;
                }

                @Override
                public String toString() {
                    return "Area{" +
                            "name='" + this.name + '\'' +
                            ", code='" + this.code + '\'' +
                            '}';
                }
            }

            @Override
            public String toString() {
                return "Headline{" +
                        "text='" + this.text + '\'' +
                        ", informations=" + this.informations +
                        '}';
            }
        }

        @Override
        public String toString() {
            return "Head{" +
                    "title='" + this.title + '\'' +
                    ", reportDateTime='" + this.reportDateTime + '\'' +
                    ", targetDateTime=" + this.targetDateTime +
                    ", targetDTDubious='" + this.targetDTDubious + '\'' +
                    ", targetDuration='" + this.targetDuration + '\'' +
                    ", validDateTime='" + this.validDateTime + '\'' +
                    ", eventID='" + this.eventID + '\'' +
                    ", infoType=" + this.infoType +
                    ", serial='" + this.serial + '\'' +
                    ", infoKind='" + this.infoKind + '\'' +
                    ", infoKindVersion='" + this.infoKindVersion + '\'' +
                    ", headline=" + this.headline +
                    '}';
        }
    }

    @Override
    public String toString() {
        return "AbstractJMAReport{" +
                "control=" + this.control +
                ", head=" + this.head +
                '}';
    }
}
