package org.jtak.auth;

import org.jtak.Config;

import java.util.Hashtable;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;

/** LDAP and Active Directory sign-in through the JDK directory client. */
public final class Ldap {
    private static final Logger LOG = Logger.getLogger(Ldap.class.getName());
    private final Supplier<Config> config;

    public Ldap(Supplier<Config> config) {
        this.config = config;
    }

    public boolean enabled() {
        Config c = config.get();
        return !c.ldapUrls.isEmpty() && !c.ldapUserBase.isEmpty();
    }

    private DirContext bind(String dn, String password) throws NamingException {
        Config c = config.get();
        Hashtable<String, Object> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, String.join(" ", c.ldapUrls));
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, dn);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put(Context.REFERRAL, "ignore");
        env.put("com.sun.jndi.ldap.connect.timeout", "5000");
        env.put("com.sun.jndi.ldap.read.timeout", "10000");
        return new InitialDirContext(env);
    }

    /** Escapes a value for use inside an LDAP search filter. */
    static String filterEscape(String v) {
        StringBuilder b = new StringBuilder();
        for (char ch : v.toCharArray()) {
            switch (ch) {
                case '\\' -> b.append("\\5c");
                case '*' -> b.append("\\2a");
                case '(' -> b.append("\\28");
                case ')' -> b.append("\\29");
                case '\0' -> b.append("\\00");
                default -> b.append(ch);
            }
        }
        return b.toString();
    }

    private record Found(String dn, Set<String> groups) {
    }

    private Found find(String username) throws NamingException {
        Config c = config.get();
        DirContext ctx = bind(c.ldapBindDn, c.ldapBindPassword);
        try {
            SearchControls sc = new SearchControls();
            sc.setSearchScope(SearchControls.SUBTREE_SCOPE);
            sc.setReturningAttributes(new String[] {"memberOf"});
            sc.setCountLimit(2);
            String filter = c.ldapUserFilter.replace("{username}", filterEscape(username));
            NamingEnumeration<SearchResult> res = ctx.search(c.ldapUserBase, filter, sc);
            if (!res.hasMore()) {
                return null;
            }
            SearchResult r = res.next();
            if (res.hasMore()) {
                return null;
            }
            Set<String> groups = new LinkedHashSet<>();
            Attribute member = r.getAttributes().get("memberOf");
            if (member != null) {
                NamingEnumeration<?> all = member.getAll();
                while (all.hasMore()) {
                    String g = groupName(String.valueOf(all.next()));
                    if (g != null) {
                        groups.add(g);
                    }
                }
            }
            return new Found(r.getNameInNamespace(), groups);
        } finally {
            ctx.close();
        }
    }

    private String groupName(String dn) {
        try {
            LdapName ln = new LdapName(dn);
            for (int k = ln.size() - 1; k >= 0; k--) {
                Rdn r = ln.getRdns().get(k);
                if (r.getType().equalsIgnoreCase("CN")) {
                    String cn = String.valueOf(r.getValue());
                    String prefix = config.get().ldapGroupPrefix;
                    if (prefix.isEmpty()) {
                        return cn;
                    }
                    return cn.startsWith(prefix) ? cn.substring(prefix.length()) : null;
                }
            }
        } catch (NamingException e) {
            // A group name that is not a valid distinguished name is not a TAK group.
            return null;
        }
        return null;
    }

    private Identity toIdentity(String username, Found f, String via) {
        Set<String> groups = f.groups.isEmpty() ? new LinkedHashSet<>(config.get().defaultGroups) : f.groups;
        boolean admin = groups.contains("ROLE_ADMIN");
        return new Identity(username, admin, groups, groups, via);
    }

    public Identity authenticate(String username, String password) {
        if (!enabled()) {
            return null;
        }
        try {
            Found f = find(username);
            if (f == null) {
                return null;
            }
            bind(f.dn, password).close();
            return toIdentity(username, f, "ldap");
        } catch (javax.naming.AuthenticationException e) {
            return null;
        } catch (NamingException e) {
            LOG.log(Level.WARNING, "LDAP sign-in failed", e);
            return null;
        }
    }

    /** Looks up group memberships for a certificate user without a password. */
    public Identity lookup(String username) {
        if (!enabled() || username.isEmpty()) {
            return null;
        }
        try {
            Found f = find(username);
            return f == null ? null : toIdentity(username, f, "certificate");
        } catch (NamingException e) {
            LOG.log(Level.WARNING, "LDAP lookup failed", e);
            return null;
        }
    }
}
