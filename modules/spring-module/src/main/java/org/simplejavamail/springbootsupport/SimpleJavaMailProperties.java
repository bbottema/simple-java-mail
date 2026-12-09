package org.simplejavamail.springbootsupport;

import lombok.Getter;
import lombok.Setter;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConflictPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.converter.config.ImportLimitsConfig;
import org.simplejavamail.config.ConfigLoader;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * @deprecated Do not use this class directly. It only generates {@code spring-configuration-metadata.json}
 * for IDE hints in {@code application.properties}.
 */
@SuppressWarnings("ConfigurationProperties")
@ConfigurationProperties(prefix = "simplejavamail")
@Getter
@Setter
@Deprecated
@edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value="UUF_UNUSED_FIELD", justification="not used at runtime")
public class SimpleJavaMailProperties {

    private Javaxmail javaxmail;
    private String transportstrategy;
    private Connection connection;
    private Conversion conversion;
    private Map<String, String> extraproperties;

    /** Named SMTP configurations used by failover routes. Each resolves independently, without inheriting root settings. */
    private Map<String, SimpleJavaMailProperties> mailers;
    /** Tries one named SMTP configuration when this configuration cannot establish a connection; it never resends after submission begins. */
    private Failover failover;

    private Smtp smtp;
    private Telemetry telemetry;
    private Proxy proxy;
    private Defaults defaults;
    private Smime smime;
    private Dkim dkim;
    private Embeddedimages embeddedimages;

    private Disable disable;
    private Custom custom;
    private Transport transport;
    private Opportunistic opportunistic;

    /** @deprecated Metadata only; runtime choices are read through Spring's Environment. */
    public static class Conversion {
        private Import importLimits;

        /** Import limits; the JavaBean name preserves the canonical {@code conversion.import} property path. */
        public Import getImport() { return importLimits; }

        /** @see #getImport() */
        public void setImport(final Import importLimits) { this.importLimits = importLimits; }

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Import {
            /**
             * Maximum original raw input size in bytes; zero explicitly selects unlimited.
             * @see ImportLimitsConfig.Builder#withMaximumInputBytes(long)
             */
            private Long maximuminputbytes;
            /**
             * Maximum admitted import nodes; zero explicitly selects unlimited.
             * @see ImportLimitsConfig.Builder#withMaximumPartCount(int)
             */
            private Integer maximumpartcount;
            /**
             * Maximum traversal depth, with root at one; zero explicitly selects unlimited.
             * @see ImportLimitsConfig.Builder#withMaximumNestingDepth(int)
             */
            private Integer maximumnestingdepth;
        }
    }

    /** @deprecated Metadata only; runtime values are read through Spring's Environment. */
    @Getter
    @Setter
    public static class Connection {
        /**
         * Advanced policy for conflicting connection declarations after Spring resolves its property sources.
         * @see MailerGenericBuilder#withConnectionConflictPolicy(ConnectionConflictPolicy)
         */
        private ConnectionConflictPolicy conflictpolicy = MailerGenericBuilder.DEFAULT_CONNECTION_CONFLICT_POLICY;
    }

    /** @deprecated Metadata only; runtime values are read through Spring's Environment. */
    @Getter
    @Setter
    public static class Telemetry {
        /** Enables the optional OpenTelemetry module using a supplied integration or the application's global instance. */
        private Boolean enabled;
        private Smtp smtp;

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Smtp {
            /** Allows a registered telemetry integration to include the SMTP relay's host and port in traces, never metric labels. */
            private Boolean endpointattributes;
        }
    }

    /**
     * @deprecated Metadata-only shape for IDE configuration hints. Runtime configuration is read from Spring's Environment.
     */
    @Getter
    @Setter
    public static class Failover {
        /** Named configuration to try after an eligible connection failure, never after message submission. */
        private String mailer;
        /** Retry and recheck timing for this configuration after a connection failure. */
        private Primary primary;
        /** Allows this route after SMTP authentication is rejected. */
        private Boolean onauthenticationfailure;
        /** Allows this route after TLS certificate or host-identity verification fails, without disabling those checks. */
        private Boolean oncertificateverificationfailure;

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Primary {
            /** Total connection-setup attempts per candidate visit, including the first. */
            private Integer connectionattempts;
            /** ISO-8601 delay between additional setup attempts. */
            private String retrydelay;
            /** ISO-8601 interval before reconsidering a failed configuration. */
            private String recheckinterval;
            /** Multiplier for increasing recheck intervals; values greater than one need an explicit maximum. */
            private Integer backoffmultiplier;
            /** Positive ISO-8601 maximum interval, at least the initial interval. */
            private String maximumrecheckinterval;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Javaxmail {
        private String debug;
        private String debugOut;
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Smtp {
        private String host;
        private String port;
        private String username;
        private String password;
        private String clienthostname;
        /** @see MailerGenericBuilder#withLegacySmtpContentSupport(boolean) */
        private Boolean legacycontentsupport;
        /** @see org.simplejavamail.api.mailer.config.ConnectionConfig.Builder#withSmtpPipelining(boolean) */
        private Boolean pipelining;
        private String localaddress;
        private String localport;
        private Ratelimit ratelimit;
        private Retry retry;

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Retry {
            /** @see MailSendRetryPolicy.Builder#withMaximumAttempts(int) */
            private Integer attempts;
            /** @see MailSendRetryPolicy.Builder#withRetryDelay(java.time.Duration) */
            private String delay;
            /** @see MailSendRetryPolicy.Builder#withRetryBackoff(int, java.time.Duration) */
            private Integer backoffmultiplier;
            /**
             * ISO-8601 maximum retry delay; required for increasing backoff.
             * @see MailSendRetryPolicy.Builder#withRetryBackoff(int, java.time.Duration)
             */
            private String maximumdelay;
            /** @see MailSendRetryPolicy.Builder#withRetryJitter(double) */
            private Double jitter;
        }

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Ratelimit {
            /** @see MailerGenericBuilder#withRateLimitGroup(String) */
            private String group;
            /** @see MailerGenericBuilder#withRateLimitBurstsAllowed(boolean) */
            private Boolean allowbursts;
            private Rule messages;
            private Rule recipients;

            /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
            @Getter
            @Setter
            public static class Rule {
                /** Positive count in the rolling period; omitted means disabled. */
                private Integer limit;
                /** Positive ISO-8601 duration, for example PT1M. Required alongside limit. */
                private String period;
            }
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Proxy {
        private String host;
        private String port;
        private String username;
        private String password;
        private Socks5bridge socks5bridge;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Socks5bridge {
            private String port;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Defaults {
        private Content content;
        private Body body;
        private String subject;
        private Recipient from;
        private Recipient replyto;
        private Recipient bounceto;
        private Delivery delivery;
        /** Whether Email defaults require RFC 8689 REQUIRETLS for onward delivery. */
        private String requiretls;
        /** Whether a recipient rejection still permits submission for the accepted recipients; omitted leaves the choice unset. */
        private Boolean sendtoacceptedrecipients;
        private Recipient to;
        private Recipient cc;
        private Recipient bcc;
        private String poolsize;
        private Async async;
        private Mailsend mailsend;
        private PoolsizeMore poolsizeMore;
        private Connectionpool connectionpool;
        /** Shared socket timeout fallback in integer milliseconds, used when an individual timeout is unspecified. */
        private String sessiontimeoutmillis;
        /** Socket connection timeout in integer milliseconds; omitted inherits the shared session timeout. */
        private String connecttimeoutmillis;
        /** Socket read timeout in integer milliseconds; omitted inherits the shared session timeout. */
        private String readtimeoutmillis;
        /** Socket write timeout in integer milliseconds; omitted inherits the shared session timeout. */
        private String writetimeoutmillis;
        private String trustallhosts;
        private String trustedhosts;
        private String verifyserveridentity;

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Mailsend {
            /** Total send budget as an ISO-8601 duration, such as PT30S; omitted means disabled. */
            private String timeout;
            private Retry retry;

            /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
            @Getter
            @Setter
            public static class Retry {
                /** @see MailSendRetryPolicy.Builder#withWaitingCapacity(int) */
                private Integer waitingcapacity;
                /** @see MailSendRetryPolicy.Builder#withMaximumMessageSize(long) */
                private Long maximummessagesize;
                /** @see MailSendRetryPolicy.Builder#withMemoryLimit(long) */
                private Long memorylimit;
            }
        }

        /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
        @Getter
        @Setter
        public static class Async {
            private Queue queue;

            /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
            @Getter
            @Setter
            public static class Queue {
                private String capacity;
                private String overflowpolicy;
                private String waittimeoutmillis;
            }
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Content {
            private Transfer transfer;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Transfer {
                private String encoding;
            }
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Body {
            private BodyPart text;
            private BodyPart html;
            private BodyPart calendar;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class BodyPart {
                private Content content;

                /**
                 * @deprecated See {@link SimpleJavaMailProperties}
                 */
                @Getter
                @Setter
                public static class Content {
                    private Transfer transfer;

                    /**
                     * @deprecated See {@link SimpleJavaMailProperties}
                     */
                    @Getter
                    @Setter
                    public static class Transfer {
                        private String encoding;
                    }
                }
            }
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Delivery {
            private Status status;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Status {
                private Notification notification;

                /**
                 * @deprecated See {@link SimpleJavaMailProperties}
                 */
                public static class Notification {
                    private String notify;
                    private Return returnValue;

                    public String getNotify() {
                        return notify;
                    }

                    public void setNotify(final String notify) {
                        this.notify = notify;
                    }

                    /* Explicit accessors retain "return" as the property segment even though it is a Java keyword. */
                    public Return getReturn() {
                        return returnValue;
                    }

                    public void setReturn(final Return returnValue) {
                        this.returnValue = returnValue;
                    }

                    /**
                     * @deprecated See {@link SimpleJavaMailProperties}
                     */
                    @Getter
                    @Setter
                    public static class Return {
                        private String option;
                    }
                }
            }
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class PoolsizeMore {
            private String keepalivetime;
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Connectionpool {
            private Clusterkey clusterkey;
            private String coresize;
            private String maxsize;
            private Claimtimeout claimtimeout;
            private Expireafter expireafter;
            private Expireaftercreation expireaftercreation;
            private Loadbalancing loadbalancing;
            private Map<String, Cluster> clusters;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Cluster {
                private Clusterkey clusterkey;
                private String coresize;
                private String maxsize;
                private Claimtimeout claimtimeout;
                private Expireafter expireafter;
                private Expireaftercreation expireaftercreation;
                private Loadbalancing loadbalancing;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Clusterkey {
                private String uuid;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Claimtimeout {
                private String millis;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Expireafter {
                private String millis;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Expireaftercreation {
                private String millis;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Loadbalancing {
                private String strategy;
            }
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Recipient {
            private String name;
            private String address;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Smime {
        private Signing signing;
        private Encryption encryption;
         private Cache cache;

         /** @deprecated Metadata only; see {@link SimpleJavaMailProperties}. */
         @Getter
         @Setter
         public static class Cache {
             /**
              * Number of key configurations kept for reuse by one factory: -1 unlimited, zero disabled, or a positive capacity.
              * @see ConfigLoader#DEFAULT_SMIME_KEY_CACHE_CAPACITY
              */
             private Integer capacity = ConfigLoader.DEFAULT_SMIME_KEY_CACHE_CAPACITY;
         }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Signing {
            private String keystore;
            private String keystorePassword;
            private String keyAlias;
            private String keyPassword;
            private String algorithm;
        }

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Encryption {
            private String certificate;
            private String keyEncapsulationAlgorithm;
            private String cipher;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Dkim {
        private Signing signing;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Signing {
            private String privateKeyFileOrData;
            private String selector;
            private String signingDomain;
            private String useLengthParam;
            private String excludedHeadersFromDefaultSigningList;
            private String headerCanonicalization;
            private String bodyCanonicalization;
            private String algorithm;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Embeddedimages {

        private Dynamicresolution dynamicresolution;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Dynamicresolution {
            private String mustbesuccesful;
            private Enable enable;
            private Base base;
            private Outside outside;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Enable {
                private String dir;
                private String url;
                private String classpath;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Base {
                private String dir;
                private String url;
                private String classpath;
            }

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Outside {
                private Base base;

                /**
                 * @deprecated See {@link SimpleJavaMailProperties}
                 */
                @Getter
                @Setter
                public static class Base {
                    private String dir;
                    private String classpath;
                    private String url;
                }
            }
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Disable {
        private All all;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class All {
            private String clientvalidation;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Custom {
        private Sslfactory sslfactory;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Sslfactory {
            private String clazz;
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Transport {
        private Mode mode;

        /**
         * @deprecated See {@link SimpleJavaMailProperties}
         */
        @Getter
        @Setter
        public static class Mode {
            private Logging logging;

            /**
             * @deprecated See {@link SimpleJavaMailProperties}
             */
            @Getter
            @Setter
            public static class Logging {
                private String only;
            }
        }
    }

    /**
     * @deprecated See {@link SimpleJavaMailProperties}
     */
    @Getter
    @Setter
    public static class Opportunistic {
        private String tls;
    }
}
