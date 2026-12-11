package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const defaultOrigin = "https://ai.7-sunday.com"

func normalizeOrigin(input string) (string, error) {
	u, err := url.Parse(input)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil ||
		(u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" ||
		u.RawPath != "" || u.Opaque != "" || strings.ContainsAny(u.Host, "\\ \t\r\n") {
		return "", errors.New("origin must be a canonical HTTPS origin")
	}
	if u.Port() == "443" {
		return "", errors.New("omit the default HTTPS port from the origin")
	}
	if u.Host != strings.ToLower(u.Host) {
		return "", errors.New("origin host must be lowercase")
	}
	return "https://" + u.Host, nil
}

func localAddress(value string) bool {
	host, port, err := net.SplitHostPort(value)
	address := net.ParseIP(host)
	number, portErr := strconv.Atoi(port)
	return err == nil && address != nil && address.IsLoopback() && portErr == nil && number >= 0 && number <= 65535
}

func serviceStore(path string) (*store, error) {
	if !filepath.IsAbs(path) {
		return nil, errors.New("an absolute private --db path is required")
	}
	return openStore(path)
}

func issue(args []string, out io.Writer) error {
	flags := flag.NewFlagSet("issue-enrollment", flag.ContinueOnError)
	dbPath := flags.String("db", "", "absolute database path")
	base := flags.String("origin", defaultOrigin, "external HTTPS origin")
	login := flags.String("username", "", "intended account username")
	lifetime := flags.Duration("ttl", 15*time.Minute, "ticket lifetime from 1m to 1h")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 || *lifetime < time.Minute || *lifetime > time.Hour {
		return errors.New("ticket lifetime must be 1m to 1h")
	}
	origin, err := normalizeOrigin(*base)
	if err != nil {
		return err
	}
	username, matched := normalizeUsername(*login)
	if !matched {
		return errors.New("set a username of 3 to 64 supported ASCII characters")
	}
	db, err := serviceStore(*dbPath)
	if err != nil {
		return err
	}
	ticket, err := secret(32)
	if err != nil {
		return err
	}
	if err := db.issueEnrollment(username, ticket, time.Now().Add(*lifetime).Unix()); err != nil {
		return err
	}
	_, err = fmt.Fprintln(out, origin+prefix+"/activate#"+ticket)
	return err
}

func serve(args []string) error {
	flags := flag.NewFlagSet("serve", flag.ContinueOnError)
	dbPath := flags.String("db", "", "absolute database path")
	base := flags.String("origin", defaultOrigin, "external HTTPS origin")
	listen := flags.String("listen", "127.0.0.1:18794", "loopback listen address")
	trustProxy := flags.Bool("trust-proxy", false, "use the loopback proxy's overwritten X-Real-IP header")
	syncConfig := flags.String("sync-config", "", "optional private synchronization mapping file")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 || !localAddress(*listen) {
		return errors.New("listen address must be a loopback IP and port")
	}
	origin, err := normalizeOrigin(*base)
	if err != nil {
		return err
	}
	db, err := serviceStore(*dbPath)
	if err != nil {
		return err
	}
	if err := db.prune(time.Now().Unix()); err != nil {
		return err
	}
	service, err := newAccountService(db, origin, *trustProxy, productionPasswordCost, time.Now)
	if err != nil {
		return err
	}
	if err := service.configureSync(*syncConfig); err != nil {
		return err
	}
	listener, err := net.Listen("tcp", *listen)
	if err != nil {
		return err
	}
	defer listener.Close()
	server := &http.Server{Handler: service.handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 80 * time.Second,
		WriteTimeout: 80 * time.Second, IdleTimeout: 45 * time.Second, MaxHeaderBytes: 16 << 10,
		ErrorLog: log.New(io.Discard, "", 0)}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	done := make(chan struct{})
	go func() {
		<-ctx.Done()
		c, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = server.Shutdown(c)
		close(done)
	}()
	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if err := db.prune(time.Now().Unix()); err != nil {
					log.Print("account maintenance failed")
				}
			}
		}
	}()
	log.Printf("account service listening on %s", listener.Addr())
	if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	<-done
	return nil
}

func main() {
	var err error
	if len(os.Args) <= 1 {
		err = errors.New("usage: account serve | issue-enrollment")
	} else {
		switch os.Args[1] {
		case "serve":
			err = serve(os.Args[2:])
		case "issue-enrollment":
			err = issue(os.Args[2:], os.Stdout)
		default:
			err = errors.New("usage: account serve | issue-enrollment")
		}
	}
	if err != nil {
		log.Print(err)
		os.Exit(1)
	}
}
