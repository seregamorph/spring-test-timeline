package com.github.seregamorph.testtimeline;

import org.springframework.beans.factory.aot.BeanRegistrationExcludeFilter;
import org.springframework.beans.factory.support.RegisteredBean;

/**
 * Excludes the {@link SpringLifecycleTrackingBean} from the AOT processing of test contexts: its definition has an
 * instance supplier, which is not supported by the AOT code generation. The generated code doesn't need it, because
 * Spring applies the context customizers at AOT runtime as well, so the bean is registered there with a new context id.
 * <p>
 * Registered in {@code META-INF/spring/aot.factories}, which is only read by Spring 6+, so this class is never loaded
 * with the older versions that don't have the {@link BeanRegistrationExcludeFilter} interface.
 *
 * @author Sergey Chernov
 */
class SpringLifecycleTrackingBeanExcludeFilter implements BeanRegistrationExcludeFilter {

    @Override
    public boolean isExcludedFromAotProcessing(RegisteredBean registeredBean) {
        return registeredBean.getBeanClass() == SpringLifecycleTrackingBean.class;
    }
}
