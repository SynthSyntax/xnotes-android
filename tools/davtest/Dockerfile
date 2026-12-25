FROM ubuntu:24.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq apache2 apache2-utils >/dev/null
COPY dav.conf /etc/apache2/sites-available/000-default.conf
RUN a2enmod dav dav_fs headers && mkdir -p /var/www/webdav/zotero && echo keep > /var/www/webdav/zotero/keep.zip && chown -R www-data: /var/www/webdav && htpasswd -bc /etc/apache2/webdav.passwd test secret
CMD ["apache2ctl","-D","FOREGROUND"]
