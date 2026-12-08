package option

// VlessXHTTPOutboundOptions configures VLESS + XHTTP (SplitHTTP) outbound
// backed by embedded Mihomo with sing-box Dialer & encrypted DNS integration.
type VlessXHTTPOutboundOptions struct {
	DialerOptions
	ServerOptions
	UUID           string `json:"uuid,omitempty"`
	Flow           string `json:"flow,omitempty"`
	PacketEncoding string `json:"packet_encoding,omitempty"`

	// Encryption carries the VLESS Encryption client string
	// (e.g. "mlkem768x25519plus.native.0rtt.<key>"); empty or "none" disables it.
	Encryption string `json:"encryption,omitempty"`
	// Network selects the Mihomo VLESS transport: "xhttp" (default) or "tcp".
	// "tcp" exists so VLESS Encryption nodes on raw TCP can use this bridge.
	Network string `json:"network,omitempty"`

	// TLS & REALITY
	TLS                  bool     `json:"tls,omitempty"`
	ServerName           string   `json:"server_name,omitempty"`
	ALPN                 []string `json:"alpn,omitempty"`
	Fingerprint          string   `json:"fingerprint,omitempty"`
	ClientFingerprint    string   `json:"client_fingerprint,omitempty"`
	ClientFingerprintAlt string   `json:"client-fingerprint,omitempty"`
	SkipCertVerify       bool     `json:"skip_cert_verify,omitempty"`
	Certificate          string   `json:"certificate,omitempty"`
	ECHEnabled           bool     `json:"ech_enabled,omitempty"`
	ECHConfig            string   `json:"ech_config,omitempty"`
	RealityPublicKey     string   `json:"reality_public_key,omitempty"`
	RealityShortID       string   `json:"reality_short_id,omitempty"`

	// XHTTP transport & XMUX / Extra JSON
	XHTTPPath          string            `json:"xhttp_path,omitempty"`
	XHTTPHost          string            `json:"xhttp_host,omitempty"`
	XHTTPMode          string            `json:"xhttp_mode,omitempty"` // auto / packet-up / stream-up / stream-one
	XHTTPHeaders       map[string]string `json:"xhttp_headers,omitempty"`
	XHTTPExtra         string            `json:"xhttp_extra,omitempty"`
	XHTTPReuse         bool              `json:"xhttp_reuse,omitempty"`
	XHTTPReuseMaxConns int               `json:"xhttp_reuse_max_conns,omitempty"`

	// Tolerate multiplex block if enabled on profile in UI
	OutboundMultiplexOptions *OutboundMultiplexOptions `json:"multiplex,omitempty"`

	// UDP
	UDP bool `json:"udp,omitempty"`
}
