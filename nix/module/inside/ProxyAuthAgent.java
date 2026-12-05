// Installs a default JVM Authenticator that answers proxy challenges with
// `https.proxyUser` and `https.proxyPassword`. The JDK ignores those properties
// unless a program sets an Authenticator, so HttpURLConnection fails with HTTP 407 on
// nono's proxy without this agent. `java-network.sh` loads it through `-javaagent`.
import java.lang.instrument.Instrumentation;
import java.net.Authenticator;
import java.net.PasswordAuthentication;

public final class ProxyAuthAgent {
  public static void premain(String args, Instrumentation inst) {
    String user = System.getProperty("https.proxyUser");
    String pass = System.getProperty("https.proxyPassword");

    if (user == null || user.isEmpty() || pass == null) {
      return;
    }

    PasswordAuthentication auth = new PasswordAuthentication(user, pass.toCharArray());

    // Answer only proxy challenges so credentials never go to an origin server.
    Authenticator.setDefault(
        new Authenticator() {
          @Override
          protected PasswordAuthentication getPasswordAuthentication() {
            if (getRequestorType() == RequestorType.PROXY) {
              return auth;
            }
            return null;
          }
        });
  }
}
