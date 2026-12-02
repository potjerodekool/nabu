package petstore.api;

import javax.annotation.processing.Generated;
import java.net.URI;
import jakarta.servlet.http.HttpServletRequest;

@Generated(value = "io.github.potjerodekool.openapi.common.generate.api.UtilsGenerator", date="2026-11-02T16:43:31.6022282")
public final class ApiUtils {

	private ApiUtils() {
	}

	public static URI createLocation(final HttpServletRequest request, final Object id) {
		final StringBuffer locationBuffer = request.getRequestURL();

		if (locationBuffer.charAt(locationBuffer.length() - 1) != '/') {
		    locationBuffer.append('/');
		}

		return URI.create(locationBuffer.append(id).toString());
	}

}
