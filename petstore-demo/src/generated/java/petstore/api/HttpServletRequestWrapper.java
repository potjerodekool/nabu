
package petstore.api;

import javax.annotation.processing.Generated;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;

@Generated(value = "io.github.potjerodekool.openapi.common.generate.api.HttpServletRequestWrapperGenerator", date="2026-11-02T16:43:31.6230978")
public class HttpServletRequestWrapper implements petstore.api.Request  {

	private final HttpServletRequest request;

	public HttpServletRequestWrapper(final HttpServletRequest request) {
		this.request = request;
	}

	@Override()
	public String getParameter(final String name) {
		return this.request.getParameter(name);
	}

	@Override()
	public String[] getParameterValues(final String name) {
		return this.request.getParameterValues(name);
	}

	@Override()
	public Map<String, String[]> getParameterMap() {
		return this.request.getParameterMap();
	}

	@Override()
	public String getRemoteAddr() {
		return this.request.getRemoteAddr();
	}

	@Override()
	public String getRemoteHost() {
		return this.request.getRemoteHost();
	}

	@Override()
	public int getRemotePort() {
		return this.request.getRemotePort();
	}

    @Override()
    public HttpServletRequest getNativeRequest() {
        return this.request;
    }
}
