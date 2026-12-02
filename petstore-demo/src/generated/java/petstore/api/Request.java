package petstore.api;

import javax.annotation.processing.Generated;
import java.util.Map;

@Generated(value = "io.github.potjerodekool.openapi.common.generate.api.RequestGenerator", date="2026-11-02T16:43:31.6170966")
public interface Request {
	String getParameter(String name);

	String[] getParameterValues(String name);

	Map<String, String[]> getParameterMap();

	String getRemoteAddr();

	String getRemoteHost();

	int getRemotePort();

	Object getNativeRequest();

}
