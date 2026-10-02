#!/bin/bash

# Deploy DEB packages

DEBIAN_DISTROS="any buster stretch wheezy jessie focal eoan disco cosmic bionic artful zesty xenial trusty hirsute jammy"

DEB_PKG_PROPS="deb.version=${RELEASE_VERSION};deb.architecture=all;deb.component=main;deb.maintainer=Wavefront;deb.name=wavefront-proxy;deb.priority=optional;deb.section=default"

for distro in ${DEBIAN_DISTROS}; do
    DEB_PKG_PROPS="${DEB_PKG_PROPS};deb.distribution=${distro}";
done

curl -u${ARTIFACTORY_USER}:${ARTIFACTORY_PASS} -XPUT ${ARTIFACTORY_URL}/${DEB_REPO}/pool/main/w/wavefront-proxy/${DEB_PACKAGE};${DEB_PKG_PROPS} -T out/${DEB_PACKAGE}


# Deploy RPM packages

declare -A RPM_DISTROS=([el]="6 7 8 9" [ol]="6 7 8 9" [fedora]="27 29 30 31" [opensuse]="42.3" [sles]="12.0 12.1 12.2")

for distro in "${!RPM_DISTROS[@]}"; do
     for ver in ${RPM_DISTROS[${distro}]}; do
         echo ${distro}: ${ver}
         for arch in "x86_64 noarch"; do
             curl -u${ARTIFACTORY_USER}:${ARTIFACTORY_PASS} -XPUT ${ARTIFACTORY_URL}/${RPM_REPO}/${distro}/${ver}/${arch}/${RPM_PACKAGE} -T out/${RPM_PACKAGE}
         done
     done
done
