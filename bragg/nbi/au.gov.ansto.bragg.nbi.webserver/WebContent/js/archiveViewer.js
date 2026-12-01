/*
 * Viewer for archived logging databases, shared by the notebook admin page and
 * the My Notebook page.
 *
 * Archived results in the database search sidebar (elements with class
 * class_div_search_archive, produced by db/searchAll and db/searchMine) are
 * made clickable with bindArchiveResults(). Clicking one shows the archive in
 * the content area (#id_content_header / #id_div_content), newest entries
 * first, ARCHIVE_PAGE_LENGTH at a time, with the search terms highlighted.
 *
 * Requires jQuery. The page passes callbacks for session handling:
 *   options.sessionValid()   - called after a successful request
 *   options.sessionExpired() - called on HTTP 401
 */

var ARCHIVE_PAGE_LENGTH = 20;

function bindArchiveResults(container, searchPattern, options) {
	$(container).find('.class_div_search_archive').click(function(e) {
		openArchive($(this).attr('archive'), $(this).children('h4').first().text(),
				searchPattern, options);
	});
}

function openArchive(archiveName, label, pattern, options) {
	// Clear the selection highlight of the page menu, if the page has one.
	if (typeof curSession !== 'undefined' && curSession != null) {
		$('#psort_' + curSession).css("color", "#eee");
		$('#tsort_' + curSession).css("color", "#eee");
		curSession = null;
	}
	$('#id_content_header').empty()
		.append($('<span></span>').text(label && label.length > 0 ? label : archiveName))
		.append('<div class="id_div_busyIndicator">&nbsp;</div>');
	$('#id_div_content').html('<div class="class_div_archive_entries"></div>');
	loadArchivePage(archiveName, null, pattern, options);
}

function loadArchivePage(archiveName, start, pattern, options) {
	var getUrl = "db/archive?name=" + encodeURIComponent(archiveName) + "&length=" + ARCHIVE_PAGE_LENGTH;
	if (start != null) {
		getUrl += "&start=" + start;
	}
	getUrl += "&" + (new Date()).getTime();
	$.get(getUrl, function(data, status) {
		if (status == "success") {
			if (options && options.sessionValid) {
				options.sessionValid();
			}
			// response format: "<first index>:<last index>;<html>"
			var split = data.indexOf(";");
			var range = data.substr(0, split).split(":");
			var last = parseInt(range[1]);
			var page = $('<div></div>').html(data.substr(split + 1));
			highlightTerms(page.get(0), pattern);
			var container = $('#id_div_content .class_div_archive_entries');
			container.append(page);
			$('#id_div_content .class_a_archive_more').remove();
			if (!isNaN(last) && last > 0) {
				var more = $('<a class="class_div_button class_a_archive_more">Load older entries</a>');
				more.click(function() {
					loadArchivePage(archiveName, last - 1, pattern, options);
				});
				$('#id_div_content').append(more);
			} else if (container.children().length == 1 && page.text().trim().length == 0 && page.find('img').length == 0) {
				container.html('<p>This archived database is empty.</p>');
			}
		}
	})
	.fail(function(e) {
		if (e.status == 401) {
			if (options && options.sessionExpired) {
				options.sessionExpired();
			}
		} else {
			alert("error loading archived database " + archiveName + ": " + e.statusText);
		}
	});
}

/*
 * Wraps each occurrence of the whitespace-separated terms of pattern found in
 * the text nodes under root in a highlight span. Markup is left untouched.
 */
function highlightTerms(root, pattern) {
	if (!pattern || pattern.trim().length == 0) {
		return;
	}
	var terms = pattern.trim().split(/\s+/).map(function(t) {
		return t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
	});
	var regex = new RegExp('(' + terms.join('|') + ')', 'gi');
	var textNodes = [];
	var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
	while (walker.nextNode()) {
		textNodes.push(walker.currentNode);
	}
	for (var i = 0; i < textNodes.length; i++) {
		var node = textNodes[i];
		var text = node.nodeValue;
		regex.lastIndex = 0;
		if (!regex.test(text)) {
			continue;
		}
		var fragment = document.createDocumentFragment();
		var lastIndex = 0;
		regex.lastIndex = 0;
		var match;
		while ((match = regex.exec(text)) !== null) {
			if (match.index > lastIndex) {
				fragment.appendChild(document.createTextNode(text.substring(lastIndex, match.index)));
			}
			var span = document.createElement('span');
			span.className = 'class_span_search_highlight';
			span.appendChild(document.createTextNode(match[0]));
			fragment.appendChild(span);
			lastIndex = regex.lastIndex;
		}
		if (lastIndex < text.length) {
			fragment.appendChild(document.createTextNode(text.substring(lastIndex)));
		}
		node.parentNode.replaceChild(fragment, node);
	}
}
